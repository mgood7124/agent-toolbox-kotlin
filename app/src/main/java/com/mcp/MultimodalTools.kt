package com.mcp

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import com.mcp.core.llm.BackendType
import com.mcp.deepseek.AuthPrefs
import com.mcp.deepseek.DeepSeekApi
import com.mcp.core.chat.isValidServerMessageId
import com.mcp.data.LocalStore
import com.mcp.deepseek.MessageEvent
import com.mcp.FileTarget.FileRef
import com.mcp.FileTarget.SafRef
import com.mcp.llm.ChatMessage
import com.mcp.llm.LLMClientFactory
import com.mcp.llm.LLMConfig
import com.mcp.llm.LLMRequest
import com.mcp.ptc.currentRunCodeSessionId
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * 多模态交互工具（第 5 节「多模态交互」）。
 *
 * 【视觉输入】只有 `read_image` 一个工具：把图片送进模型做视觉理解（OCR 文字转录、
 * 对象 / 界面 / 布局描述、报错截图解读）。OpenAI 兼容后端**会话内看图**：原图经
 * [VisionImageInbox] 作为带 imageUrls 的 user 消息附进当前会话（紧随工具结果），主模型
 * 亲眼看到原图、自己完成 OCR / 理解，不再旁路另起视觉请求转述（转述有损耗，图也永远
 * 不进主上下文）；DeepSeek 逆向走 upload_file → ref_file_ids 接进当前会话（服务器侧
 * 会话树里图在上下文内）；其余后端（LiteRT / MNN / Web）维持一次性视觉请求。
 *
 * 为什么不再保留「本地像素/元数据特征」那个独立工具：它与读图目标重叠，却给不出图里的
 * 文字与语义，模型拿着宽高 / 平均色 / 色块网格反而容易据此编造内容。低成本元数据
 * （宽高 / MIME / 是否疑似截图）仍以 `image_meta` 附在 read_image 的结果里，仅作辅助。
 *
 * 本模块只做「读图 / 理解图」，不含文生图：Images API 依赖后端实现 `/images/generations`，
 * 在 DeepSeek 逆向等后端上必然 404，故不提供 `generate_image`。
 */
/** 视觉理解单张图片的字节上限（8 MB）：超出后拒绝 base64，避免内存/请求体爆炸。 */
private const val MAX_VISION_IMAGE_BYTES = 8L * 1024 * 1024

/**
 * 无会话上下文时视觉问答使用的服务端会话 key。
 *
 * 只是一个**稳定常量**，不是新会话：DeepSeek 对不存在的 chat_session_id 会按「新分支」
 * 建一次会话，但后续同类调用都会落进同一个 —— 不会每调一次就在会话列表里冒一个游离会话，
 * 也不会额外占用配额。
 */
private const val LOCAL_VISION_SESSION_KEY = "vision-oneshot"

/**
 * 在 OpenAI 后端工具结果的信封上标注「本轮附带了原图」。
 *
 * 为什么要有这个标记：`read_image` 返回时并不立刻把图发出去 —— 图登记进
 * [VisionImageInbox]，由工具续聊（ChatBridge.continueOpenAI）排空后作为独立的 user 消息
 * 附在**本批全部** tool 消息之后（多模态 image_url 只能由 user 消息承载，插在本批 tool
 * 与下一批调用之间会成为 DeepSeek 按位置配对时判定的楔子）。
 *
 * 于是「本批之后还有下一批调用」时，这条 tool 结果与它的附图在请求里被隔开了。
 * 出站配对修复（ResponsesApi.repairToolPairing）会把这段间隔当成历史污染做「上提楔入条目」，
 * 附图因此被挪到调用之前（模型看不到图）或被判成脏结构。带上这个标记，修复过程就能
 * 认出「这处间隔是本轮自己造成的、附图就在后面的追加段里」，从而不做任何重排。
 *
 * 标记是**合法 JSON 字段**，不是私有信封格式：三套结果协议（行式 / XML / JSON）都只是把
 * handler 返回的字符串原样作为结果正文，加字段对模型同样可见且语义自明（图确实随本轮附上）。
 *
 * ## 只能由「真的把图发出去了」的那一段代码盖
 *
 * 这个标记断言的是**既成事实**（图已经在发给模型的那份请求里），不是意图。因此它必须由
 * 桥侧在拼出带图的请求快照之后才盖上（[com.mcp.ChatBridge.visionAttachmentMarks]）；
 * 若由工具自己盖，就会出现「图被丢掉、信封却说附上了」的谎报——模型据此凭空描述图片，
 * 正是这次要根除的污染源（见 MultimodalContextTest 的同名契约）。
 *
 * @param raw 工具结果正文（JSON 对象字符串）
 * @param toolName 工具名
 */
internal fun withVisionAttachment(raw: String, toolName: String): String {
    val o = runCatching { JSONObject(raw) }.getOrNull() ?: return raw
    return o.put(VISION_ATTACHED_FIELD, toolName).toString()
}

/** 信封里「已随请求附上原图」的字段名（与 ResponsesApi 的出站配对修复共用同一事实源）。 */
const val VISION_ATTACHED_FIELD = "attached_tool"

/**
 * OpenAI 后端的「会话内看图」注入箱：read_image 不再旁路另起一次独立视觉请求
 * （旁路 = 换一个空上下文替模型看图、再把描述文字转述回来 —— 转述有损耗，
 * 图也永远不进主对话上下文）。
 *
 * 工具把 dataUrl 登记到这里就返回；ChatBridge 在工具续聊（continueOpenAI）里排空，
 * 作为带 imageUrls 的 user 消息附在本批 tool 结果之后 —— 走的正是**用户附件同一条通道**
 * （user 消息的 imageUrls → OpenAI Chat 的 image_url / Responses 的 input_image），
 * 区别只有一点：附件挂在「用户提问」那条消息上，而本工具是模型在工具调用中途要图，
 * 所以改成追加一条附带图的 user 消息，排在 tool 之后（tool 消息是纯文本，承载不了图）。
 *
 * **语义是「本轮附件」，不是「下轮附件」**：图只随本轮的请求发出一次，本轮结束即作废，
 * 绝不会在下一轮突然冒出来。这一点是刻意的 ——
 * 无状态缓冲（openAIMessages）跨轮增量累积，图一旦写进缓冲，此后每个请求都会重发同一张
 * base64 data URL，直到会话被压缩或重播：token 按轮次线性放大，大图可直接把请求体撑到
 * 网关拒绝。所以它只拼进本轮 LLMRequest 的快照，缓冲本身保持干净。
 *
 * 「本轮」的边界由**登记水位**判定：每条图带上登记时发起方会话缓冲的末尾下标
 * （`SessionState.visionCursor`），续聊只排空水位不超过当前水位的图。于是即便登记方
 * 与排水方的顺序被时间打乱（停止、放弃续聊、上一轮续聊晚于下一轮提问），滞留的图也
 * 不会被下一个不相干的续聊当成「本轮附图」附上去。
 *
 * 按 sid 分桶：sid 来自执行期上下文（SessionElement 跨线程迁移，见 PtcAudit KDoc），
 * 主对话直调与 PTC 子调用读到的都是发起方会话。图片只在「登记 → 本轮排空」的窗口内存活：
 * 续聊被停止（isStopping）或本轮收尾（handleDone）时清空。
 */
object VisionImageInbox {
    /** 一张待附原图 + 它登记时所在会话的缓冲水位 + 发起它的那次工具调用序号（见 [add] / [drain]）。
     *
     * callSeq 把「图」与「那次 read_image 的结果」绑死：出站时只有被带上的图，才算它的
     * 调用真的把原图发给了模型（见 ChatBridge.visionAttachmentMarks）。
     */
    private data class Entry(val dataUrl: String, val cursor: Int, val callSeq: Long)

    /** sid → 待附图，登记顺序即注入顺序。 */
    private val bucket = ConcurrentHashMap<String, ConcurrentLinkedQueue<Entry>>()

    /**
     * 登记一张待附原图。
     *
     * @param cursor 登记时刻**发起方会话缓冲的末尾下标**（调用方传 `SessionState.visionCursor`）。
     *   排水端据此判断这张图是否还属于当前这一轮：不是「谁先到谁先拿」，而是「只拿本轮的」。
     */
    fun add(sid: String, dataUrl: String, cursor: Int, callSeq: Long) {
        bucket.computeIfAbsent(sid) { ConcurrentLinkedQueue() }.add(Entry(dataUrl, cursor, callSeq))
    }

    /**
     * 取走并清空该会话的待附图，**只返回登记水位不超过 [upto] 的那些**。
     *
     * 为什么需要水位：登记方（工具 handler）跑在工具线程池上、排水方（续聊）跑在会话的
     * 流协程上，两者只靠「登记的图总会被下一次续聊排空」互相假设。一旦这个假设被时间打断——
     * 用户中途停止、续聊因 isStopping 放弃、上一轮的续聊晚于下一轮提问开始——
     * 滞留的图就会被下一个不相干的续聊当成「本轮附图」附上去：模型看到一张早已问过的旧图，
     * 却没有任何对应的本轮请求。
     *
     * 水位由提问轮在开始时写入（`openAIRequest` 取当时缓冲末尾），续聊排水时用它做上界：
     * 本轮登记的图水位必然 ≤ 它，滞留到下一轮的旧图水位必然 > 它（下一轮的缓冲更长），
     * 于是被这一层直接丢弃 —— 与 [clear] 的「停止即作废」是同一语义的并发安全版本。
     */
    fun drain(sid: String, upto: Int): List<PendingImage> {
        val entries = bucket.remove(sid)?.toList() ?: return emptyList()
        return entries.filter { it.cursor <= upto }.map { PendingImage(it.dataUrl, it.callSeq) }
    }

    /** 单调递增的调用序号（唯一用途：把一张图钉到发起它的那次 read_image 上）。 */
    private val callSeq = java.util.concurrent.atomic.AtomicLong()

    /** 为一次 read_image 调用分配序号。 */
    fun nextCallSeq(): Long = callSeq.incrementAndGet()

    /** 排空出来的一张待附原图：dataUrl + 发起它的那次工具调用序号。 */
    data class PendingImage(val dataUrl: String, val callSeq: Long)

    /**
     * 丢弃未附的图（停止续聊 / 本轮收尾时调用，避免滞留到后续轮次）。
     *
     * @return 是否真的丢掉了东西 —— 调用方据此决定要不要留一条日志。
     *   丢弃本身是有信息量的事件：它意味着「有人登记了图，但那张图一次都没发出去」。
     */
    fun clear(sid: String): Boolean = bucket.remove(sid)?.isNotEmpty() == true
}

/** 未指定 prompt 时的默认视觉理解指令。 */
private const val DEFAULT_VISION_PROMPT =
    "请详细描述这张图片的内容：图中主要对象、文字（如有请尽量逐字转录）、界面/布局（若是截图或报错信息），以及有助于理解这张图的关键细节。"

/**
 * 视觉理解工具：把图片送进模型做视觉理解（文字转录 / OCR / 对象与布局描述等）。
 * 是【视觉输入】子项的「视觉 LLM」落地。三条通路按后端分派：
 *  - **OpenAI 兼容 —— 会话内看图**：图经 [VisionImageInbox] 附进当前会话（user 消息
 *    imageUrls，紧随工具结果），主模型亲眼看到原图、自己完成理解。不再旁路另起
 *    一次性视觉请求转述：转述有损耗，且图永远不进主对话。
 *  - **DeepSeek 逆向**：upload_file → 轮询解析 → ref_file_ids 引用发进当前会话
 *    （服务器侧会话树里图在上下文内），锚点回写保证续聊不失忆。
 *  - **其余后端（LiteRT / MNN / Web）**：一次性视觉请求，返回描述文字。
 *
 * 宽高 / MIME / 是否疑似截图这类低成本元数据由 [imageMetaJson] 附在结果里（`image_meta`），
 * 仅作辅助：真正识别图中文字与内容永远靠模型看原图，不靠元数据猜。
 *
 * @param context Android 上下文（用于 SAF 解析与内容解析器）。
 * @param auth 登录态/后端配置，用于构造视觉 LLM 客户端。
 * @param sessionIdProvider 当前会话 id：OpenAI 分支据此把图附给**发起方**的会话，
 *   DeepSeek 分支据此接进用户自己的对话。用 provider 而不是快照值 —— 会话可随时
 *   切换，快照会过期。无默认值：默认成 PtcAudit 的进程级绑定会让「直调
 *   read_image」也悄悄落到某个会话上（不传 = 调用方明确表示没有会话上下文）。
 */
fun readImageTool(
    context: Context,
    auth: AuthPrefs,
    sessionIdProvider: () -> String?,
): ToolDef = tool("read_image") {
    description = "把图片交给模型做视觉理解（OCR 文字转录、对象/界面/布局描述、报错截图解读）。OpenAI 兼容后端：原图在**本轮**随请求附上（紧随本批工具结果之后），由你本人查看图片作答，无需依赖转述；返回结果含 path/format/image_attached_this_round（原图已登记，随本轮的请求一起发出，只发这一次）/image_meta，其中 image_meta 是低成本本地元数据（宽高/MIME/大小/是否疑似截图），仅作辅助，不替代看图。DeepSeek 逆向：自动走 upload_file → ref_file_ids 上传并接进当前会话，返回描述文字；其余后端为一次性视觉请求。路径为绝对路径或相对于 filesDir 的路径。"
    string("path") { description = "图片文件路径（绝对路径 或 相对于 filesDir 的路径）" }
    string("prompt") {
        description = "对图片的具体提问/要求（如「逐字转录图中所有文字」「这是什么报错」）。走旁路视觉请求的后端把它作为看图指令；OpenAI 后端图片直接附给会话、你自己就看得到图，此参数可不填，也可作为弱提示帮助你判断关注点。缺省为通用描述指令。"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val path = args.requireStr("path", "read_image")
                val prompt = args["prompt"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: DEFAULT_VISION_PROMPT
                val (target, err) = resolveTarget(context, path)
                if (err != null) return@runCatching errJson(err)

                val image = readImageForVision(context, target)
                    ?: return@runCatching errJson("无法读取或编码图片（文件不存在、超过 ${MAX_VISION_IMAGE_BYTES / (1024 * 1024)} MB 上限，或内容不是有效图片）")

                val sid = sessionIdProvider()
                // 唯一调用序号：图箱条目与结果信封共用它，桥侧据此在真正把图发出去之后
                // 才给信封盖上「已附图」，避免工具在没发出去的请求里宣称自己附了图。
                val callSeq = VisionImageInbox.nextCallSeq()
                when (auth.getBackend()) {
                    BackendType.DEEPSEEK_REVERSE -> {
                        // 服务器侧会话树内看图：upload_file → ref_file_ids 接进当前会话，
                        // 锚点回写（syncDeepSeekVisionAnchor）保证用户接着提问不失忆。
                        val description = describeImageViaDeepSeek(
                            context, auth, target, prompt, sid,
                        )
                            ?: return@runCatching errJson("视觉模型未返回任何内容（请确认已配置的模型支持图片输入）")
                        JSONObject()
                            .put("path", image.displayPath)
                            .put("format", image.format)
                            .put("description", description)
                            .toString()
                    }
                    BackendType.OPENAI -> {
                        // 会话内看图：图登记进注入箱，ChatBridge 在工具续聊时作为
                        // user 消息的 imageUrls 附在 tool 结果之后 —— 主模型下一轮
                        // 亲眼看到原图，OCR/理解自己完成，不经任何转述。
                        // prompt 无需另传：调用参数就在上下文里，模型自己的提问自己看得见。
                        if (sid.isNullOrBlank()) return@runCatching errJson(
                            "OpenAI 后端的 read_image 需在会话内调用（当前没有会话上下文，无法把图附给主对话）"
                        )
                        // 登记水位 = 发起方会话当前的轮次水位（openAIRequest 每轮写入）：
                        // 续聊只排空「本轮」登记的图，跨轮滞留的旧图不会被误附（见 VisionImageInbox.drain）。
                        val cursor = SessionStateStore.states[sid]?.visionCursor
                            ?: return@runCatching errJson(
                                "read_image 需在会话的对话轮次内调用（当前会话没有进行中的提问轮）"
                            )
                        VisionImageInbox.add(sid, image.dataUrl, cursor, callSeq)
                        JSONObject()
                            .put("path", image.displayPath)
                            .put("format", image.format)
                            // 字段名说的是「本轮」，不是「下一轮」：图只随**本轮**的请求发出一次。
                            // 机制上它登记在箱里、由本轮的续聊（continueOpenAI）排在本批 tool 之后的
                            // 追加段送出；本轮就此结束（典型：调用藏在 run_code 里）时没有可续聊的请求，
                            // 图当场作废 —— 既不跨轮滞留，也不会在下一轮突然冒出来。
                            // 因此这里只说「本轮会附上」，不说「已经附上了」：信封的附图章由桥侧在
                            // 真把它拼进请求快照之后才盖，模型才不会凭空断言自己看到了图。
                            .put("image_attached_this_round", true)
                            .put("call_seq", callSeq)
                            .put("image_meta", imageMetaJson(context, target))
                            .put("note", "原图已登记：它会随**本轮**的请求作为附图发出（只发这一次，本轮结束即作废，不会带到下一轮）。" +
                                "本条结果里没有图像内容本身；读到附图后请直接基于原图作答，image_meta 仅为本地元数据辅助。")
                            .toString()
                            // 不在这里盖「已附图」：图此刻只是登记在箱里，还没进任何请求。
                            // 盖章由桥侧在真的把它拼进请求快照之后完成（ChatBridge.visionAttachmentMarks），
                            // 这样「信封说附了图」与「请求里真有图」永远同时成立。
                    }
                    // LiteRT / MNN / Web 自动化：一次性视觉请求（协议无状态 / 本地模型的
                    // 多模态能力视实现而定），结果以描述文字回传。
                    else -> {
                        val description = describeImageViaOpenAI(auth, image, prompt, sid)
                            ?: return@runCatching errJson("视觉模型未返回任何内容（请确认已配置的模型支持图片输入）")
                        JSONObject()
                            .put("path", image.displayPath)
                            .put("format", image.format)
                            .put("description", description)
                            .toString()
                    }
                }
            }.getOrElse { e ->
                errJson(e.message ?: e.toString())
            }
        }
    }
}

/**
 * 旁路视觉请求（LiteRT / MNN / Web 后端）：把 data URL 作为多模态 image_url 消息发给
 * LLMClientFactory 建出的当前后端客户端，收集 SSE 内容作为描述文字。
 *
 * OpenAI 兼容后端已不走这里 —— 改走 [VisionImageInbox] 会话内看图（主模型本人看图），
 * 见 readImageTool 的 KDoc。[sessionId] 只为与 DeepSeek 分支签名一致而保留，
 * 本函数无会话语义（协议无状态）。
 */
private suspend fun describeImageViaOpenAI(
    auth: AuthPrefs,
    image: VisionImage,
    prompt: String,
    @Suppress("UNUSED_PARAMETER") sessionId: String? = null,
): String? {
    val client = LLMClientFactory.create(auth)
    val request = LLMRequest(
        messages = listOf(ChatMessage(role = "user", content = prompt, imageUrls = listOf(image.dataUrl))),
        tools = null,
        config = LLMConfig(
            model = "", // 空串 → OpenAIClient 回退到用户配置的模型名
            temperature = auth.getOpenAITemperature(),
            maxTokens = auth.getOpenAIMaxTokens()
        )
    )
    val content = StringBuilder()
    var error: String? = null
    client.sendMessage(request).collect { ev ->
        when (ev) {
            is MessageEvent.Content -> content.append(ev.delta)
            is MessageEvent.Error -> error = ev.throwable.message ?: ev.throwable.toString()
            else -> {}
        }
    }
    error?.let { throw RuntimeException(it) }
    return content.toString().trim().ifEmpty { null }
}

/**
 * DeepSeek 逆向协议：走 `POST /file/upload_file` 上传本地图片 → 轮询解析 →
 * `ref_file_ids` 引用发 prompt → 收集 SSE 文本返回。
 *
 * 会话归属：**接进用户自己的会话**（[sessionId]），任何后端都不另起会话。
 * 旧实现每次调用都 createSession() 新建一次性会话，有两个实际后果：
 *  1. 模型在空会话里看图，看不到当前对话上下文，工具退化成孤立 OCR；
 *  2. 每调一次就在会话列表里多一个游离会话，且与主会话共用同一 token 额度，容易撞 429。
 *
 * 处理完把新的助手消息 id 写回会话锚点，否则用户接着提问会挂到发图之前的锚点上。
 *
 * 必须在后台线程调用：内部含 PoW 求解 + 网络请求。
 */
private suspend fun describeImageViaDeepSeek(
    context: Context,
    auth: AuthPrefs,
    target: FileTarget,
    prompt: String,
    sessionId: String?
): String? {
    val token = auth.getToken()
        ?: throw RuntimeException("read_image 需先登录 DeepSeek")
    val f = when (target) {
        is FileRef -> target.file
        is SafRef -> {
            val tmp = File(System.getProperty("java.io.tmpdir"), "ds_vision_${System.nanoTime()}")
            context.contentResolver.openInputStream(target.doc.uri)?.use { inp ->
                tmp.outputStream().use { inp.copyTo(it) }
            } ?: throw RuntimeException("无法从 SAF 读取图片：${target.displayPath}")
            tmp
        }
        else -> throw RuntimeException("无法读取图片文件")
    }
    try {
        if (!f.exists() || !f.isFile) throw RuntimeException("图片文件不存在：${f.absolutePath}")
        val fileId = DeepSeekApi.uploadImage(token, f)
        DeepSeekApi.waitForFileReady(token, fileId)
        val (chatSessionId, parentMessageId) = resolveDeepSeekVisionSession(context, token, sessionId)
        val sb = StringBuilder()
        var error: String? = null
        DeepSeekApi.sendMessage(
            token = token,
            chatSessionId = chatSessionId,
            prompt = prompt,
            thinkingEnabled = false,
            searchEnabled = false,
            parentMessageId = parentMessageId,
            refFileIds = listOf(fileId)
        ).collect { ev ->
            when (ev) {
                is MessageEvent.Content -> sb.append(ev.delta)
                // 服务端为这一轮分配了新的助手消息 id —— 必须回写，否则用户在主会话里
                // 接着提问会挂到发图之前的锚点上，服务端当成新分支，表现为「发完图就失忆」。
                is MessageEvent.MessageId -> syncDeepSeekVisionAnchor(context, sessionId, ev.id)
                is MessageEvent.Error -> error = ev.throwable.message ?: ev.throwable.toString()
                else -> {}
            }
        }
        error?.let { throw RuntimeException(it) }
        return sb.toString().trim().ifEmpty { null }
    } finally {
        // 仅清理本方法为 SAF 文档创建的临时文件；FileRef 直读的原始文件不动。
        if (f.name.startsWith("ds_vision_")) runCatching { f.delete() }
    }
}

/**
 * 解析本次视觉请求应落在哪个服务端会话、接在哪条父消息之后。
 *
 * 顺序与 ChatBridge 的三层口径一致：进程内会话态 → 磁盘轮转状态 → 本地 sid 兜底。
 *  - 会话态有 serverSessionId 就用它（压缩轮转过的会话，本地 sid 已不是服务端 id）；
 *  - 否则读 LocalStore.SessionRotation（冷启动时进程内态还没建）；
 *  - 都没有 = 从没轮转过，本地 sid 本身就是服务端会话 id（抓包实证）。
 *
 * 父锚点同理：内存没有就读 ds_sess_cur_<sid>.txt，并过滤非法值
 * （历史 bug 曾把 file-<uuid> 写进锚点，发上去会被当成新分支，历史全丢）。
 */
private fun resolveDeepSeekVisionSession(
    context: Context,
    token: String,
    sessionId: String?
): Pair<String, String?> {
    if (sessionId.isNullOrBlank()) {
        // 没有会话上下文（会话外调用）：仍要能跑，但**不新建会话** ——
        // 新建会在会话列表里留下一个永不使用、又共享同一额度的游离会话。
        // 用调用方自己的持久化 key（LocalStore 的本地 sid 空间）当聊天会话 id，
        // 服务端对未知 id 会按「新分支」处理，效果等价于一次干净提问。
        return LOCAL_VISION_SESSION_KEY to null
    }
    val tag = LocalStore.backendTag(BackendType.DEEPSEEK_REVERSE)
    val st = SessionStateStore.states[sessionId]
    val rotation = st?.serverSessionId
        ?: LocalStore.loadSessionRotation(context, tag, sessionId)?.serverSessionId
    val serverSessionId = rotation?.takeIf { it.isNotBlank() } ?: sessionId
    val fromState = st?.parentMessageId
    val fromDisk = LocalStore.loadSessionCurrentId(context, tag, sessionId)
    var parent = (fromState ?: fromDisk)?.takeIf { isValidServerMessageId(it) }
    // 本地锚点未必是**主链末端**：编辑重发 / 重新生成 / 删除后，磁盘上那份"当前消息"
    // 可能指在别处。接错位置不会报错，只会答非所问 —— 所以本地没有锚点时向服务端要一次
    // 权威的 current_message_id。拉取失败（离线 / 服务异常）就退回无锚点，不让网络挡住看图。
    if (parent.isNullOrBlank()) {
        parent = runCatching { DeepSeekApi.getHistoryMessages(token, serverSessionId).first }
            .getOrNull()?.takeIf { isValidServerMessageId(it) }
    }
    return serverSessionId to parent
}

/**
 * 把本轮视觉问答产生的助手消息 id 写回会话续聊锚点（内存 + 磁盘）。
 *
 * 只在确实是服务端消息 id 时落盘：SSE 偶尔会下发 file-<uuid> 之类非消息 id，
 * 写进去会让下一次正常提问被判定为「新分支」。
 */
private fun syncDeepSeekVisionAnchor(context: Context, sessionId: String?, messageId: String?) {
    if (sessionId.isNullOrBlank() || !isValidServerMessageId(messageId)) return
    val anchor = messageId
    SessionStateStore.states[sessionId]?.parentMessageId = anchor
    runCatching {
        LocalStore.saveSessionCurrentId(
            context,
            LocalStore.backendTag(BackendType.DEEPSEEK_REVERSE),
            sessionId,
            anchor,
        )
    }
}

/** 从 OpenAI 风格错误体（{"error":{"message":...}}）里摘出可读信息，摘不出就返回原文前 300 字。 */
private fun extractApiError(raw: String?): String {
    if (raw.isNullOrBlank()) return "(空响应)"
    return runCatching {
        val o = JSONObject(raw)
        when (val e = o.opt("error")) {
            is JSONObject -> e.optString("message", raw)
            null -> o.optString("message", raw)
            else -> o.optString("message", raw)
        }
    }.getOrElse { raw.take(300) }
}


private data class VisionImage(
    val dataUrl: String,
    val displayPath: String,
    val format: String
)

/**
 * 把图片读入内存并编码为 data URL（`data:<mime>;base64,...`）。
 * 用魔数判型得到 MIME（不信任扩展名），超过 [MAX_VISION_IMAGE_BYTES] 或读不到字节则返回 null。
 */
private fun readImageForVision(context: Context, target: FileTarget): VisionImage? {
    val bytes: ByteArray
    val displayPath: String
    when (target) {
        is FileTarget.FileRef -> {
            val f = target.file
            if (!f.exists() || !f.isFile) return null
            if (f.length() > MAX_VISION_IMAGE_BYTES) return null
            bytes = f.readBytes()
            displayPath = f.absolutePath
        }
        is FileTarget.SafRef -> {
            if (target.doc.length() > MAX_VISION_IMAGE_BYTES) return null
            bytes = context.contentResolver.openInputStream(target.doc.uri)?.use { it.readBytes() } ?: return null
            displayPath = target.displayPath
        }
        is FileTarget.None -> return null
    }
    if (bytes.isEmpty()) return null
    val format = detectImageFormat(bytes.copyOf(minOf(bytes.size, 16)))
    val mime = mimeForFormat(format)
    val dataUrl = "data:$mime;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"
    return VisionImage(dataUrl, displayPath, format)
}

/**
 * 只取低成本本地元数据，供 read_image 的 OpenAI 返回作为辅助信息。
 * 不读取全图像素、不做网格，不替代原图视觉理解。
 */
private fun imageMetaJson(context: Context, target: FileTarget): JSONObject {
    val (displayPath, sizeBytes, openStream) = when (target) {
        is FileTarget.FileRef -> {
            val f = target.file
            if (!f.exists() || !f.isFile) {
                return JSONObject().put("error", "文件不存在或不是文件")
            }
            Triple(f.absolutePath, f.length()) { f.inputStream() as InputStream? }
        }
        is FileTarget.SafRef -> Triple(
            target.displayPath,
            target.doc.length(),
        ) { context.contentResolver.openInputStream(target.doc.uri) }
        is FileTarget.None -> return JSONObject().put("error", "无法解析图片路径")
    }

    val head = openStream()?.use { readHead(it, 16) } ?: ByteArray(0)
    val format = detectImageFormat(head)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    openStream()?.use { BitmapFactory.decodeStream(it, null, bounds) }
    val width = bounds.outWidth
    val height = bounds.outHeight

    return JSONObject()
        .put("path", displayPath)
        .put("width", width)
        .put("height", height)
        .put("mime_type", bounds.outMimeType ?: mimeForFormat(format))
        .put("format", format)
        .put("file_size", sizeBytes)
        .put("is_probable_screenshot", isProbableScreenshot(width, height))
}

/** 从流中读取最多 [n] 字节（尽量读满，读不到为止）。兼容低 API：不用 InputStream.readNBytes。 */
private fun readHead(input: InputStream, n: Int): ByteArray {
    val buf = ByteArray(n)
    var off = 0
    while (off < n) {
        val r = input.read(buf, off, n - off)
        if (r < 0) break
        off += r
    }
    return if (off == 0) ByteArray(0) else buf.copyOf(off)
}

/** 依据魔数判定图片格式（不依赖扩展名）。 */
private fun detectImageFormat(b: ByteArray): String {
    fun sig(offset: Int, vararg bytes: Int): Boolean {
        if (offset + bytes.size > b.size) return false
        for ((i, v) in bytes.withIndex()) {
            if ((b[offset + i].toInt() and 0xFF) != v) return false
        }
        return true
    }
    return when {
        sig(0, 0xFF, 0xD8, 0xFF) -> "JPEG"
        sig(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> "PNG"
        sig(0, 0x47, 0x49, 0x46, 0x38) && b.size >= 6 &&
            (((b[4].toInt() and 0xFF) == 0x37) || ((b[4].toInt() and 0xFF) == 0x39)) &&
            ((b[5].toInt() and 0xFF) == 0x61) -> "GIF"
        sig(0, 0x42, 0x4D) -> "BMP"
        sig(0, 0x52, 0x49, 0x46, 0x46) && sig(8, 0x57, 0x45, 0x42, 0x50) -> "WEBP"
        sig(4, 0x66, 0x74, 0x79, 0x70) -> "HEIF"
        sig(0, 0x49, 0x49) -> "TIFF"
        sig(0, 0x4D, 0x4D) -> "TIFF"
        else -> "UNKNOWN"
    }
}

/** 格式 → MIME 兜底映射（当 BitmapFactory 未给出 outMimeType 时使用）。 */
private fun mimeForFormat(format: String): String = when (format) {
    "JPEG" -> "image/jpeg"
    "PNG" -> "image/png"
    "GIF" -> "image/gif"
    "BMP" -> "image/bmp"
    "WEBP" -> "image/webp"
    "HEIF" -> "image/heif"
    "TIFF" -> "image/tiff"
    else -> "application/octet-stream"
}

private fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

private fun reducedRatio(w: Int, h: Int): String {
    val g = gcd(w, h)
    return if (g <= 1) "$w:$h" else "${w / g}:${h / g}"
}

/** 常见移动端屏幕宽高比（约分后的整数形式），用于粗判是否为截图。 */
private val COMMON_SCREEN_RATIOS = setOf(
    "16:9", "9:16", "8:5", "5:8", "4:3", "3:4", "20:9", "9:20",
    "2:1", "1:2", "13:6", "6:13", "7:3", "3:7", "19:9", "9:19", "18:9", "9:18"
)

private fun isProbableScreenshot(w: Int, h: Int): Boolean = reducedRatio(w, h) in COMMON_SCREEN_RATIOS