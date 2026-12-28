package com.mcp.data

import android.content.Context
import com.mcp.core.chat.ChatMessage
import com.mcp.core.chat.ChatSession
import com.mcp.core.chat.TitleSource
import com.mcp.core.llm.BackendType
import com.mcp.data.persistence.JsonlPersistenceBackend
import com.mcp.data.persistence.SessionLogCompactor
import com.mcp.data.persistence.SessionLogShrink
import com.mcp.data.persistence.HistoryWithPtc
import com.mcp.data.persistence.PersistenceCoordinator
import com.mcp.serialization.McpJson
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

/**
 * 本地持久化：会话列表 + 每个会话的消息气泡（含思考/回复）。
 *
 * 用途：冷启动或**无网络**时，先渲染本地缓存内容，避免界面空白；
 * 联网成功后再用服务端数据刷新并回写。
 *
 * ⚠️ 后端隔离：不同 LLM 后端使用不同的文件命名空间，避免混用。
 *   统一收拢到 `<filesDir>/Chat/` 下：
 *   - 会话列表：`Chat/<tag>_sessions.json`（ds_sessions.json / oa_sessions.json）
 *   - 每会话目录：`Chat/<tag>/<sid>/`，内含 `Workspace/`（该会话产生的文件）、
 *     `<tag>_msg_<sid>.json`（会话消息日志）、`<tag>_token_flow_<sid>.jsonl`（请求流水）、
 *     `<tag>_sess_cur_<sid>.txt`（续聊锚点）。
 *   - 会话 id 带 `<tag>-` 前缀时（如 `oa-<uuid>`），目录名去掉该前缀（如 `Chat/oa/<uuid>`）。
 * OpenAI 兼容协议本身无"会话列表"概念（无状态，靠 messages 数组带上下文），
 * 其会话列表纯本地管理，不调用任何远端会话 API。
 *
 * 单会话消息已改为「事件溯源 JSONL 会话日志」：由 [PersistenceCoordinator] 编排
 * （append-only 追加、惰性物化 header、torn-tail 崩溃自愈、有界 LRU 游标状态、按会话串行化），
 * 底层物理读写走 [JsonlPersistenceBackend]。本对象仅保留同步门面 API，其余会话列表逻辑不变。
 */
object LocalStore {

    /** 依据后端类型返回文件命名空间标签。 */
    fun backendTag(backend: BackendType): String = when (backend) {
        BackendType.DEEPSEEK_REVERSE -> "ds"
        BackendType.OPENAI -> "oa"
        // Web 自动化：无服务端状态，历史本地维护，独立命名空间避免与另两个后端串味。
        BackendType.WEB_AUTOMATION -> "wa"
        BackendType.LITERT -> "lt"
        // MNN 本地模型：同样无服务端状态，独立命名空间。
        BackendType.MNN -> "mn"
    }

    /**
     * DeepSeek 服务端消息 id 合法性：1..u32 的正整数字符串（无 +/空格/0x/小数）。

     * 用途：加载会话列表时过滤已被污染的续聊锚点。历史上 SSE 帧中的
     * `file-<uuid>` 曾被当作消息 id 落盘为 currentMessageId，若直接放行，
     * 续聊会因 parent_message_id 非法而被服务端视为「新分支」，历史全丢。
     *
     * ⚠️ 实现已收敛到 `com.mcp.core.chat.isValidServerMessageId`（单一事实源），
     * app 侧的 `MessageIdSpace.isValidServerId` 也调它。
     *
     * 此前这里复制了一份，且与 app 侧**已经分叉**：本实现用逐字符 isDigit() 拒绝 "+123"，
     * 而 app 侧走 toLongOrNull()（Long.parseLong 接受前导加号）把 "+123" 判为有效。
     * 同一会话锚点在两条路径上结论相反，漂移后果是续聊被视为新分支、历史全丢，
     * 且只在真机复现。依赖方向合法：data -> core。
     */
    private fun isValidServerMessageId(id: String?): Boolean =
        com.mcp.core.chat.isValidServerMessageId(id)

    // ───────────────────────── 会话日志协调器 ─────────────────────────

    /**
     * 会话日志「大字段外置」的根目录名：`<filesDir>/log-shrink`。
     *
     * 不复用 `spill`：那是上下文层 [com.mcp.compaction.ToolResultSpill] 的命名空间（`spill/<sessionId>/`，
     * 带配额淘汰和孤儿回收）。两套目录的清理规则不同，混用会互相误删。
     */
    private const val SHRINK_ROOT = SessionLogShrink.SPILL_ROOT_DIR

    /** 每 tag 一个协调器（有界 LRU 游标状态），进程内共享、按 tag 串行化。 */
    private val coordinators = HashMap<String, PersistenceCoordinator>()
    private val coordinatorsLock = Any()

    private fun coordinatorFor(ctx: Context, tag: String): PersistenceCoordinator =
        synchronized(coordinatorsLock) {
            coordinators.getOrPut(tag) {
                PersistenceCoordinator(JsonlPersistenceBackend(ctx.filesDir, tag), tag)
            }
        }

    /**
     * 会话存储根目录：`<filesDir>/Chat/`。
     * 每个后端一个子目录（ds/oa），每个会话再一个子目录，会话内用 `Workspace/` 存放
     * 该会话产生的文件。会话列表文件位于 `Chat/<tag>_sessions.json`（保持历史命名）。
     */
    private fun chatRoot(ctx: Context) = File(ctx.filesDir, "Chat")

    /** 会话目录：`<filesDir>/Chat/<tag>/<sid>`。会话 id 带 `<tag>-` 前缀时目录名去掉该前缀。 */
    private fun sessionDir(ctx: Context, tag: String, sid: String): File =
        File(File(chatRoot(ctx), tag), sid.removePrefix("$tag-"))

    /** 会话目录路径。供 [TokenFlowStore] 复用（它要读写同一批分片文件）。 */
    fun sessionDirOf(ctx: Context, tag: String, sid: String): File = sessionDir(ctx, tag, sid)

    /**
     * 直接读取某个会话的续聊锚点（parent_message_id），**不经过会话列表**。
     *
     * 为什么需要它：loadSessions 只能读到「App 会话列表里存在的会话」，
     * 而 /v1 网关的绑定会话可能是外部请求指定的 id（服务端 UUID），
     * 它不一定在 ds_sessions.json 里 —— 此时按列表查找返回 null，
     * 锚点被当成 null 下发，服务端每次开新分支，
     * 表现为「消息 id 不延续、历史接不上」。
     *
     * 而 saveSessionCurrentId 是按 sid 直接写 per-session 文件的，
     * 所以按同一个 sid 直接读文件就能拿到。ds 命名空间仍做合法性校验
     * （防历史脏值 file-uuid 被当成锚点回传）。
     */
    fun loadSessionCurrentId(ctx: Context, tag: String, sid: String): String? {
        val fromFile = runCatching {
            sessCurFile(ctx, tag, sid).readText().trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
        val fallback = runCatching {
            loadSessions(ctx, tag).firstOrNull { it.id == sid }?.currentMessageId
        }.getOrNull()
        return (fromFile ?: fallback)?.takeIf { tag != "ds" || isValidServerMessageId(it) }
    }


    /** 会话工作目录：模型在本会话中产生/修改文件的可读写落点。 */
    fun workspaceDir(ctx: Context, tag: String, sid: String): File =
        File(sessionDir(ctx, tag, sid), "Workspace")

    /** 确保会话目录与 Workspace 目录存在，返回 Workspace 目录绝对路径（供系统提示词注入等使用）。 */
    fun ensureSessionWorkspace(ctx: Context, tag: String, sid: String): File {
        val ws = workspaceDir(ctx, tag, sid)
        runCatching { ws.mkdirs() }
        return ws
    }

    private fun sessionsFile(ctx: Context, tag: String) = File(chatRoot(ctx), "${tag}_sessions.json")
    private fun sessCurFile(ctx: Context, tag: String, sid: String) = File(sessionDir(ctx, tag, sid), "${tag}_sess_cur_$sid.txt")
    private fun sessRotationFile(ctx: Context, tag: String, sid: String) =
        File(sessionDir(ctx, tag, sid), "${tag}_sess_rotation_$sid.json")

    // ───────────────────────── 会话列表 ─────────────────────────

    /**
     * 每个会话列表文件一把锁（按绝对路径分，不同后端命名空间互不阻塞）。
     *
     * 为什么必须在 LocalStore 内部串行：`saveSessions` 是**整份覆盖**写，而调用方普遍是
     * `loadSessions → 改内存 → saveSessions` 的三段式。这些调用点分属三套**互不排斥**的锁
     * （SessionTitleCoordinator 的 saveMutex、ChatBridge 的 historyLock、Tabs/Settings 的主线程）：
     * 两个写者各读到同一份旧列表、各改一处、后落盘的那份把前一份的改动整段覆盖掉 ——
     * 表现是「刚新建的会话在磁盘上消失，界面里还在，下次启动就没了」。
     * 唯一 tmp 名只能防「互相截断」，防不了这种**丢更新**。
     */
    private val listLocks = ConcurrentHashMap<String, Any>()

    private fun lockFor(f: File): Any = listLocks.getOrPut(f.absolutePath) { Any() }

    fun loadSessions(ctx: Context, tag: String): List<ChatSession> {
        val f = sessionsFile(ctx, tag)
        synchronized(lockFor(f)) { return loadSessionsLocked(ctx, tag, f) }
    }

    private fun loadSessionsLocked(ctx: Context, tag: String, f: File): List<ChatSession> =
        readSessionsFile(f) { hydrateAnchor(ctx, tag, it) }

    /**
     * 文件级读取（不含 Context，便于单测）：解析失败回退 `.bak`，两者都坏才返回空列表。
     *
     * @param hydrate 逐条补全「需要额外读盘」的字段（目前是续聊锚点）。
     */
    internal fun readSessionsFile(f: File, hydrate: (ChatSession) -> ChatSession = { it }): List<ChatSession> {
        if (!f.exists()) return emptyList()
        // `readText` 自己也会抛（EACCES / IO 错误 / 文件被别的进程锁住）。这种「读不出来」
        // 与「解析失败」的后果完全一样 —— 都是主文件不可用、应该回退到 .bak。
        // 此前直接调用，异常会冒泡给调用方，列表页就卡在「读会话列表」这一步上（§1.4）。
        val decoded = runCatching { f.readText() }.getOrNull()?.let { decodeSessions(it) }
        if (decoded != null) return decoded.map(hydrate)
        // 主文件解析不出来（写了一半被系统杀掉 / 磁盘满 / 手改坏）：回退到 .bak。
        // 为什么必须回退：下面 saveSessions 是「整份覆盖」写，一旦主文件坏了，此前调用方
        // 读到空列表后随手一存（新建会话、改标题都会存），就把仅存的历史列表也覆盖成 1 条，
        // 消息文件还在、会话却再也回不到列表里。
        val bak = bakFile(f)
        if (bak.exists()) {
            val fromBak = runCatching { bak.readText() }.getOrNull()?.let { decodeSessions(it) }
            if (fromBak != null) {
                // 自愈：把备份内容写回主文件，下次就不用再走这条回退路径
                runCatching { f.writeText(McpJson.encodeToString(fromBak)) }
                return fromBak.map(hydrate)
            }
        }
        // 主文件与备份都解析不出来：返回空列表（保存前会先判旧文件是否可解析，不会覆盖好数据）
        return emptyList()
    }

    /** 解析会话列表 JSON；失败返回 null（调用方据此区分「空列表」与「文件坏了」）。 */
    internal fun decodeSessions(text: String): List<ChatSession>? =
        runCatching {
            // McpJson（ignoreUnknownKeys + coerceInputValues + isLenient）宽松解析本地缓存，
            // 对稍不规范的旧缓存 JSON 更鲁棒；字段名经 @SerialName 与磁盘格式对齐。
            McpJson.decodeFromString<List<ChatSession>>(text)
        }.getOrNull()

    /** 补上续聊锚点（per-session 小文件优先，回退 JSON 字段）。 */
    private fun hydrateAnchor(ctx: Context, tag: String, s: ChatSession): ChatSession {
        // 仅 ds 命名空间校验锚点合法性（1..u32 正整数）：历史上 ds_sessions.json
        // 曾被 file-<uuid> 污染，脏值若在此放行并回写，会盖掉服务端正确值，
        // 使该会话续聊时 parent_message_id 变成 null，历史全丢。详见
        // com.mcp.chat.MessageIdSpace.isValidServerId。
        val fromFile = runCatching {
            sessCurFile(ctx, tag, s.id).readText().takeIf { it.isNotEmpty() }
        }.getOrNull()
        val cur = (fromFile ?: s.currentMessageId?.takeIf { it.isNotEmpty() })
            ?.takeIf { tag != "ds" || isValidServerMessageId(it) }
        return if (cur == s.currentMessageId) s else s.copy(currentMessageId = cur)
    }

    /** 列表文件的备份路径（与主文件同目录，`<tag>_sessions.json.bak`）。 */
    private fun bakFile(f: File) = File(f.parentFile, f.name + ".bak")

    /**
     * 整份写回会话列表（原子提交 + 保留上一份好文件）。
     *
     * 三处都必须这么做：
     *  1. **先写 .tmp 再 rename**：`writeText` 直接截断主文件，写到一半进程被杀就留下半个
     *     JSON —— 下次 loadSessions 解析失败=空列表，随后任一次保存把空列表写回去，
     *     会话列表就永久丢了（消息文件还在，但界面上再也看不到）。rename 在 ext4 上是原子的。
     *  2. **只在旧文件仍可解析时才备份**：否则等于把半份坏文件备份成「好备份」。
     *  3. rename 失败（跨分区/文件被占用）时退回直接写，宁可牺牲原子性也不能丢这次改动。
     *
     * @return null 表示已落盘；非 null 是失败原因。**调用方不得静默忽略**（§1.4）：
     *   写盘失败的表现是「这次操作看起来成功了、下次启动却回到旧状态」，不留日志就无从排查。
     */
    fun saveSessions(ctx: Context, tag: String, list: List<ChatSession>): Throwable? {
        val f = sessionsFile(ctx, tag)
        // 读改写整段串行：唯一 tmp 名只能防「互相截断」，防不了两个写者互相覆盖（丢更新）。
        synchronized(lockFor(f)) { return saveSessionsLocked(f, list) }
    }

    private fun saveSessionsLocked(f: File, list: List<ChatSession>): Throwable? {
        var failure: Throwable? = null
        runCatching {
            f.parentFile?.mkdirs()
            val text = McpJson.encodeToString(list)
            // tmp 名**必须带唯一成分**。saveSessions 的调用点分属三套互不相关的锁：
            // SessionTitleCoordinator 的 saveMutex、ChatBridge 的 historyLock、Tabs/Settings
            // 的主线程 —— 它们彼此不互斥，同一 tag 完全可能被两个写者同时落盘。
            // 固定名 `xxx.json.tmp` 时，两个写者会互相截断对方正在写的临时文件，先完成
            // rename 的那个把「另一份半截 JSON」盖上主文件，下次 loadSessions 解析失败
            // 当成坏文件 → 界面会话列表永久变空（正文还在，但再也列不出来）。
            val tmp = File(f.parentFile, f.name + "." + System.nanoTime() + ".tmp")
            tmp.writeText(text)
            // 备份这一步必须自己吞异常：旧文件「存在但读不出来」（被占用 / 权限 / IO 错误）
            // 时如果让 readText 抛出去，会被外层 runCatching 连坐 —— 整次保存直接作废，
            // 而调用方看到的是「保存成功返回、内容却没变」。备份只是附加保障，不该有否决权。
            runCatching {
                if (f.exists() && decodeSessions(f.readText()) != null) {
                    val bak = bakFile(f)
                    runCatching { if (bak.exists()) bak.delete() }
                    runCatching { f.copyTo(bak, overwrite = true) }
                }
            }
            if (!replaceFileAtomically(tmp, f)) {
                f.writeText(text)
                runCatching { tmp.delete() }
            }
        }.onFailure { failure = it }
        return failure
    }

    /**
     * 原子「读改写」：读取、修改、落盘整段在文件锁内完成。
     *
     * 为什么需要它：`loadSessions(...) → 改列表 → saveSessions(...)` 是三段式，两个写者
     * 交错时后落盘的那份会把前一份的改动整段覆盖（**丢更新**：刚新建的会话在磁盘上消失，
     * 界面里还在，下次启动就没了）。凡是「只改一两个会话字段」的调用点都该走这里。
     *
     * @param mutate 在**磁盘上最新**列表的可变副本上修改；返回 false 表示放弃本次写入
     *   （例如目标会话已不存在），此时不落盘并返回 null。
     * @return null 表示已落盘或按 mutate 的意愿跳过；非 null 是失败原因（调用方应记日志）。
     */
    fun updateSessions(
        ctx: Context,
        tag: String,
        mutate: (MutableList<ChatSession>) -> Boolean,
    ): Throwable? = updateSessionsIn(sessionsFile(ctx, tag), { hydrateAnchor(ctx, tag, it) }, mutate)

    /** 文件级实现（不含 Context，便于单测）：读 → 改 → 落盘，全程持同一把文件锁。
     *  参数顺序刻意让 `mutate` 在最后：尾随 lambda 才能自然表示「要做什么修改」，
     *  否则会被绑到 `hydrate` 上（Kotlin 尾随 lambda 永远取最后一个形参）。 */
    internal fun updateSessionsIn(
        f: File,
        hydrate: (ChatSession) -> ChatSession = { it },
        mutate: (MutableList<ChatSession>) -> Boolean,
    ): Throwable? {
        synchronized(lockFor(f)) {
            val current = readSessionsFile(f, hydrate).toMutableList()
            val write = try {
                mutate(current)
            } catch (t: Throwable) {
                return t
            }
            if (!write) return null
            return saveSessionsLocked(f, current)
        }
    }

    /**
     * 更新某会话的"当前消息锚点"（续聊 parent 锚点），并落盘。
     *
     * 优化：写 per-session 小文件而不是全量 load+save 会话列表（O(1) vs O(N)）。
     * 下次 loadSessions 时优先从此文件读取 currentMessageId，回退到 JSON 中的字段。
     */
    fun saveSessionCurrentId(ctx: Context, tag: String, sessionId: String, currentMessageId: String?) {
        val file = sessCurFile(ctx, tag, sessionId)
        runCatching {
            if (currentMessageId != null) {
                file.parentFile?.mkdirs()
                file.writeText(currentMessageId)
            } else file.delete()
        }
    }

    // ───────────────────────── 分支选择状态（◀ 分支 k/N ▶ 箭头） ─────────────────────────

    private fun branchStateFile(ctx: Context, tag: String, sid: String) =
        File(sessionDir(ctx, tag, sid), "${tag}_sess_branch_$sid.json")

    /**
     * 保存某会话的**分支选择状态**（分叉点 ◀/▶ 箭头选中的分支）。
     *
     * 前端 `activeTurn`（parentId -> 选中 turn 索引）与 `userSwitched`（parentId -> 用户是否
     * 手动切换过）此前只活在 WebView 内存里：切走/重启后 `activeTurn` 为空，`recomputeVisibility`
     * 会退回「最新一轮」默认值——用户手动切到的旧分支丢失，必须重新点箭头找回来。
     * 这里把它按会话落盘，加载历史后回填，实现「重启后仍停在原分支」。
     *
     * @param json 前端序列化的 `{"activeTurn":{...},"userSwitched":{...}}`；空/无状态则删除文件
     */
    fun saveBranchState(ctx: Context, tag: String, sid: String, json: String?) {
        val file = branchStateFile(ctx, tag, sid)
        runCatching {
            if (json.isNullOrBlank() || json == "{}" || json == "{\"activeTurn\":{},\"userSwitched\":{}}") {
                file.delete()
            } else {
                file.parentFile?.mkdirs()
                file.writeText(json)
            }
        }
    }

    /** 读取某会话的分支选择状态（JSON）；文件不存在/损坏返回空串（前端按「无状态=默认最新」处理）。 */
    fun loadBranchState(ctx: Context, tag: String, sid: String): String = runCatching {
        val f = branchStateFile(ctx, tag, sid)
        if (!f.exists()) "" else f.readText()
    }.getOrDefault("")

    /**
     * 会话轮转状态（DeepSeek session rotation 专用，随会话落盘）。
     *
     * 上下文压缩后会新建一个服务端会话：新的 chat_session_id、消息 id 重新从 1 开始。
     * 这两项都必须在本地留痕，否则进程被杀后：
     *  - 请求会退回旧的（已满的）服务端会话，轮转被静默撤销；
     *  - 本地气泡 id 的换算基准丢失，锚点会被算错。
     *
     * @param serverSessionId 轮转后实际使用的服务端会话 id（空 = 未轮转过，沿用本地 sid）
     * @param idOffset        本地 id = 服务端 id + idOffset（见 MessageIdSpace）
     */
    @kotlinx.serialization.Serializable
    data class SessionRotation(
        @kotlinx.serialization.SerialName("server_session_id")
        val serverSessionId: String = "",
        @kotlinx.serialization.SerialName("id_offset")
        val idOffset: Long = 0L
    )

    /** 读取会话轮转状态；文件不存在/损坏返回 null（调用方按「未轮转过」处理）。 */
    fun loadSessionRotation(ctx: Context, tag: String, sid: String): SessionRotation? = runCatching {
        val f = sessRotationFile(ctx, tag, sid)
        if (!f.exists()) null else McpJson.decodeFromString<SessionRotation>(f.readText())
    }.getOrNull()

    /**
     * 写入会话轮转状态。两项都归零时删除文件（回到「未轮转过」的语义），
     * 避免留下一个空的 rotation 文件让后续判断变复杂。
     */
    fun saveSessionRotation(ctx: Context, tag: String, sid: String, rotation: SessionRotation) {
        runCatching {
            val f = sessRotationFile(ctx, tag, sid)
            if (rotation.serverSessionId.isBlank() && rotation.idOffset <= 0L) {
                f.delete()
                return
            }
            f.parentFile?.mkdirs()
            f.writeText(McpJson.encodeToString(rotation))
        }
    }

    // ───────────────────────── 单会话消息气泡（事件溯源日志） ─────────────────────────

    /** 读取某会话的已提交消息前缀（扫描 + torn-tail 自愈）。 */
    fun loadMessages(ctx: Context, tag: String, sid: String): List<ChatMessage> =
        coordinatorFor(ctx, tag).load(sid)

    /**
     * 一次读盘同时取出「模型历史消息」与「每条消息挂的 PTC 子调用」（键 = 消息 id）。
     *
     * 为什么需要它：PTC 子调用是折叠在消息事件上的旁路数据，而 [loadMessages] 只返回
     * [ChatMessage]（领域模型里没有这个字段）。历史回放想画出工具卡片，就必须从同一份
     * 日志里把两边一起拿出来 —— 分两次读会拿到两份可能不一致的快照（中间有 append），
     * 而且等于把整份日志解码两遍。
     *
     * @return 消息列表 + `消息id → 子调用列表`（没有子调用的消息不出现在 map 里）
     */
    fun loadHistory(ctx: Context, tag: String, sid: String): HistoryWithPtc =
        coordinatorFor(ctx, tag).loadHistory(sid)

    /**
     * 取回落盘层外置的工具原文（见 [SessionLogShrink]）。
     *
     * 历史里超过 8 KB 的工具入参/结果在写盘时被换成了「引用串 + 1.2 KB 预览」，读回来仍然是引用串
     * —— 这是刻意的：还原就会把几十 MB 重新拉进内存，正是要避免的那件事。
     * 只有用户真的点开某张工具卡片、或要把这段历史发给模型时，才用这个方法按引用读一次全文。
     *
     * @param reference 日志里的引用串（`«spill:…»…`）；传入普通文本会返回 null。
     * @return 外置的原文；不是引用串、或文件已被清理时返回 null。
     */
    fun loadSpill(
        ctx: Context,
        tag: String,
        reference: String,
        maxChars: Int = Int.MAX_VALUE,
    ): String? =
        SessionLogShrink.resolve(reference, JsonlPersistenceBackend(ctx.filesDir, tag), maxChars)

    /**
     * 某会话的外置目录：`<filesDir>/spill/<tag>/<sid去掉tag前缀>/`。
     * 路径规则与写入方 [SessionLogShrink.spillRelDir] 共用同一份实现，避免删错目录。
     */
    private fun spillDir(ctx: Context, tag: String, sid: String): File =
        File(File(ctx.filesDir, SHRINK_ROOT), SessionLogShrink.spillRelDir(tag, sid))

    /**
     * 一次性给**存量**大会话日志瘦身（配合 [SessionLogShrink] / [SessionLogCompactor]）。
     *
     * 新写入的日志已经不会再膨胀，但磁盘上已有的百 MB 级文件不会自己变小 —— 那种会话一点开仍然
     * 会 `readText + split + 全量解码` 打爆堆（真实事故）。所以启动后在 IO 线程扫一遍。
     *
     * 设计上的克制：
     * - 只处理超过阈值的文件（默认 8 MB），小日志连读都不读；
     * - 流式逐行重写，峰值内存与日志总大小无关；
     * - 任何异常都保持原文件不动（先写 `.compact.tmp`，变小才原子替换）；
     * - 幂等：压缩过的文件下次自然低于阈值，不会被反复处理。
     *
     * @return 被压缩的会话数（0 表示没有需要处理的）。
     */
    fun compactLargeSessions(
        ctx: Context,
        triggerBytes: Long = SessionLogCompactor.TRIGGER_BYTES,
    ): Int {
        val root = chatRoot(ctx)
        if (!root.isDirectory) return 0
        val tags = root.listFiles() ?: return 0
        var total = 0
        for (dir in tags) {
            if (!dir.isDirectory) continue
            // 每个后端子目录（oa / ds / …）各自一个 backend，tag 名即目录名。
            val backend = JsonlPersistenceBackend(ctx.filesDir, dir.name)
            total += SessionLogCompactor.compactAll(dir, dir.name, backend, triggerBytes)
            // 顺手清掉「会话已删、外置文件还在」的孤儿目录（内容寻址不会误删仍在用的文件）。
            SessionLogCompactor.purgeSpillOrphans(File(File(ctx.filesDir, SHRINK_ROOT), dir.name), dir)
        }
        return total
    }

    /**
     * 追加一条消息事件到会话日志（append-only，不整体重写文件）。
     * 借鉴 deepseek-harness 的追加式会话日志：每条消息即时、独立落盘，
     * 会话进行中切走再切回也不会因「最后统一快照覆盖」而丢失中间消息。
     * 首次写入会自动「惰性物化」header 行，旧 JSON 数组/裸 JSONL 数据在下次写入时自然迁移。
     */
    fun appendMessage(ctx: Context, tag: String, sid: String, msg: ChatMessage) {
        coordinatorFor(ctx, tag).append(sid, msg)
    }

    /**
     * 追加一条任意类型的会话事件：与消息共用同一份 append-only 日志，但不进 [loadMessages]。
     *
     * ⚠️ 这类旁路事件不参与 [rebuildMessages] 的重建，编辑/重新生成/压缩时会被丢弃。
     * PTC 子调用请改用 [overlayPtcCalls]（折叠进所属消息行，随消息一起活、一起重建）。
     */
    fun appendSessionEvent(ctx: Context, tag: String, sid: String, ev: com.mcp.data.persistence.SessionLogEvent) {
        coordinatorFor(ctx, tag).appendEvent(sid, ev)
    }

    /**
     * 追加一条压缩检查点：前 [shadowedCount] 条对话消息被 [summary] 摘要取代，尾部保留
     * [retainedCount] 条原文。
     *
     * 与普通旁路事件不同，压缩检查点**会在 [rebuildMessages] 时被原样保留**（见
     * PersistenceCoordinator.rebuild）：它就是「这份上下文已经压过」的唯一凭证，丢了它，
     * 每次重铺历史都会把压掉的内容搬回来，压缩完全白做。
     */
    fun appendCompactionCheckpoint(
        ctx: Context,
        tag: String,
        sid: String,
        summary: String,
        shadowedCount: Int,
        retainedCount: Int,
        retainedStart: ChatMessage? = null,
    ) {
        coordinatorFor(ctx, tag).appendCompactionCheckpoint(sid, summary, shadowedCount, retainedCount, retainedStart)
    }

    fun checkpointForBranch(ctx: Context, tag: String, sid: String, chain: List<ChatMessage>): Pair<String, Int>? =
        coordinatorFor(ctx, tag).checkpointForBranch(sid, chain)

    /** 读出该会话最近一次压缩检查点（摘要 + 被替换条数 + 保留条数）；没有则 null。 */
    fun loadCompactionCheckpoint(ctx: Context, tag: String, sid: String): Triple<String, Int, Int>? =
        coordinatorFor(ctx, tag).loadCompactionCheckpoint(sid)

    /**
     * 把一段 PTC 子调用折叠进 [messageId] 那条消息行（原子覆写整份日志）。
     *
     * @return 是否找到目标消息；false = 消息还没落盘，调用方放弃本次折叠即可（不报错）
     */
    fun overlayPtcCalls(
        ctx: Context,
        tag: String,
        sid: String,
        messageId: String,
        calls: List<com.mcp.data.persistence.PtcToolPayload>
    ): Boolean = coordinatorFor(ctx, tag).overlayPtcCalls(sid, messageId, calls)

    /** 全量重建会话日志（拉取服务端历史、编辑/重新生成改写历史时用）。 */
    fun rebuildMessages(ctx: Context, tag: String, sid: String, list: List<ChatMessage>) {
        coordinatorFor(ctx, tag).rebuild(sid, list)
    }

    /** 截断回滚点文件：`<filesDir>/Chat/<tag>/<sid>/<tag>_sess_truncrollback_<sid>.json`。 */
    private fun truncateRollbackFile(ctx: Context, tag: String, sid: String) =
        File(sessionDir(ctx, tag, sid), "${tag}_sess_truncrollback_$sid.json")

    /**
     * 保存「重新生成 / 编辑重发」截断**之前**的历史快照（回滚点）。
     *
     * 为什么必须落盘：截断的结果**立刻**写进会话日志（原回复从磁盘上消失），
     * 而回滚点此前只活在内存里 —— 进程被系统杀掉 / 崩溃时快照一起没了，
     * 原回复就再也回不来（§4.13「截断落盘 + 可回滚」缺一不可）。
     *
     * 文件存在 = 那一轮没走到终态（成功会删、失败会回滚删、停止定稿会删），
     * 加载会话时可据此把历史恢复到截断前的状态。
     *
     * @param snapshot 截断前的历史；传 null 表示删除回滚点（已消费 / 已定稿）。
     */
    fun saveTruncateRollback(ctx: Context, tag: String, sid: String, snapshot: List<ChatMessage>?) {
        val file = truncateRollbackFile(ctx, tag, sid)
        runCatching {
            if (snapshot == null) {
                file.delete()
            } else {
                file.parentFile?.mkdirs()
                file.writeText(McpJson.encodeToString(snapshot))
            }
        }
    }

    /** 读回滚点快照；无文件 / 解析失败返回 null（调用方按「没有回滚点」处理）。 */
    fun loadTruncateRollback(ctx: Context, tag: String, sid: String): List<ChatMessage>? {
        val file = truncateRollbackFile(ctx, tag, sid)
        if (!file.exists()) return null
        return runCatching { McpJson.decodeFromString<List<ChatMessage>>(file.readText()) }.getOrNull()
    }


    /** 易变段槽位快照文件：<filesDir>/Chat/<tag>/<sid>/<tag>_sess_volatile_<sid>.json。 */
    private fun volatileSlotFile(ctx: Context, tag: String, sid: String) =
        File(sessionDir(ctx, tag, sid), "${tag}_sess_volatile_$sid.json")

    /**
     * 保存「上一轮出站缓冲里的易变段槽位」快照（下标 + 正文）。
     *
     * 为什么必须落盘：seed 重铺时 ChatBridge 用 oldSurface = st.openAIMessages.toList()
     * 把易变段按原下标插回去（见 VolatileSlotReinsert）—— 可那份快照只活在进程内存里。
     * 进程被杀（SwipeUpClean / 系统回收）后重启，oldSurface 是空的，插回判据不成立，
     * 易变段被追加到缓冲末尾 → 前缀从原来的槽位处断开。真机 oa-f09410ee seq 5924：
     * 记忆索引从绝对下标 886 被搬到 1360，命中率 99.85% → 62.78%（一轮白付 20 万 token）。
     *
     * 落盘的是槽位（下标 + 正文），不是整份缓冲：整份缓冲几 MB，槽位只有几 KB。
     *
     * @param slots 槽位列表（下标升序）；空列表 = 删除快照文件。
     */
    fun saveVolatileSlots(ctx: Context, tag: String, sid: String, slots: List<VolatileSlotSnapshot>) {
        val file = volatileSlotFile(ctx, tag, sid)
        runCatching {
            if (slots.isEmpty()) {
                file.delete()
            } else {
                file.parentFile?.mkdirs()
                file.writeText(McpJson.encodeToString(slots))
            }
        }
    }

    /** 读易变段槽位快照；无文件 / 解析失败返回空列表（调用方按「没有快照」处理）。 */
    fun loadVolatileSlots(ctx: Context, tag: String, sid: String): List<VolatileSlotSnapshot> {
        val file = volatileSlotFile(ctx, tag, sid)
        if (!file.exists()) return emptyList()
        return runCatching { McpJson.decodeFromString<List<VolatileSlotSnapshot>>(file.readText()) }
            .getOrDefault(emptyList())
    }

    /** 删除某会话的本地消息缓存（如需要清理时调用）。 */
    fun deleteMessages(ctx: Context, tag: String, sid: String) {
        coordinatorFor(ctx, tag).delete(sid)
        // 日志已删，外置的工具原文再没人引用 —— 一并清掉，否则 spill 目录只增不减。
        runCatching { spillDir(ctx, tag, sid).deleteRecursively() }
    }

    /**
     * 删除某会话中指定 id 的消息（从本地消息日志中移除并重建）。
     * 删除目标消息及其之后的所有消息（保持 parentId 链完整）。
     */
    fun deleteMessage(ctx: Context, tag: String, sid: String, messageId: String) {
        val msgs = loadMessages(ctx, tag, sid)
        val idx = msgs.indexOfFirst { it.id == messageId }
        if (idx < 0) return
        val trimmed = msgs.take(idx)
        if (trimmed.isEmpty()) deleteMessages(ctx, tag, sid) else rebuildMessages(ctx, tag, sid, trimmed)
    }

    //
    // 流水（Token 看板明细）已迁到 [TokenFlowStore]：按小时分片 + 按需读取。
    // 旧的三件套（saveTokenFlow / loadTokenFlow / deleteTokenFlow）整体删除而不是留成转发，
    // 因为 loadTokenFlow 的签名（一次性 List）正是「点开看一条就 OOM」的成因——
    // 留着转发等于把坑留在原地。调用方见 ChatBridge 的 restoreTokenFlow /
    // getTokenFlowPage / getTokenFlowDetail 三处，均已改调分片接口。
    //
    // 旧格式文件（<tag>_token_flow_<sid>.jsonl，无小时后缀）不再读取，
    // 由 [TokenFlowStore.deleteLegacyTokenFlowFiles] 清理。


    /** 删除整个会话：会话列表条目 + 消息缓存 + 续聊锚点 + 流水记录 + 会话目录（含 Workspace）。 */
    fun deleteSession(ctx: Context, tag: String, sid: String) {
        val updated = loadSessions(ctx, tag).filterNot { it.id == sid }
        saveSessions(ctx, tag, updated)
        deleteMessages(ctx, tag, sid)
        // sessionDir 内含分支状态文件，deleteRecursively 一并清掉，无需单独处理。
        runCatching { sessionDir(ctx, tag, sid).deleteRecursively() }
    }

    /**
     * 重命名会话标题并持久化（用户手动重命名入口）。
     *
     * 会把 titleSource 标成 [TitleSource.USER]——这是「AI 自动命名不要覆盖我」的唯一凭据，
     * 漏标会导致用户刚改的名字被下一次自动命名冲掉。
     */
    fun renameSession(ctx: Context, tag: String, sid: String, title: String) {
        val updated = loadSessions(ctx, tag).map {
            if (it.id == sid) it.copy(title = title, titleSource = TitleSource.USER) else it
        }
        saveSessions(ctx, tag, updated)
    }

    /**
     * 仅在当前标题可被自动覆盖时改名（AI 自动命名专用）。
     *
     * 「可覆盖」= titleSource 不是 USER。判定放在**同一次 load→save 内**完成，
     * 而不是让调用方先读再写：两次操作之间有窗口，用户恰好在这期间手动改名的话，
     * 基于旧快照的判断会放行覆盖，用户的名字就丢了。
     *
     * @return true 表示已写入；false 表示因用户已命名（或会话不存在）而跳过
     */
    fun renameSessionIfAuto(ctx: Context, tag: String, sid: String, title: String): Boolean {
        val list = loadSessions(ctx, tag)
        val target = list.firstOrNull { it.id == sid } ?: return false
        if (!isTitleOverridable(target.titleSource)) return false
        saveSessions(ctx, tag, list.map {
            if (it.id == sid) it.copy(title = title, titleSource = TitleSource.AI) else it
        })
        return true
    }

    /**
     * 标题是否允许被自动命名覆盖。
     *
     * UNKNOWN（旧会话）刻意归为不可覆盖：本字段引入前创建的会话，其标题可能正是
     * 用户手动起的，无从区分时宁可少改也不错改。
     *
     * 注意 [migrateTitleSourceUnknown] 会把「明显是系统生成」的旧标题改判为 AUTO，
     * 让它们重新可被 AI 覆盖；真正的用户命名仍留在 UNKNOWN。
     */
    fun isTitleOverridable(source: TitleSource): Boolean =
        source == TitleSource.AI || source == TitleSource.AUTO

    /**
     * 一次性迁移：把「明显由系统生成」的 UNKNOWN 标题改判为 [TitleSource.AUTO]。
     *
     * 背景：titleSource 引入前，标题由 [ChatBridge.suggestTitle] 用「首条消息截断」填充，
     * 且不带来源标记 → 反序列化后全是 UNKNOWN。而 UNKNOWN 被判定为不可覆盖，
     * 结果 **AI 自动命名对所有这些历史会话都不生效**。
     *
     * 判据刻意保守，只迁移能**证明确属系统生成**的：
     *  - 标题恰好等于「该会话首条用户消息的截断」（suggestTitle 的算法）；
     *  - 或标题本身就是空/占位值。
     * 只要标题与首条消息不一致，就认为是用户改过的，保持 UNKNOWN 不动。
     *
     * @return 被改判的会话数（0 表示无需迁移）
     */
    fun migrateTitleSourceUnknown(ctx: Context, tag: String): Int {
        val list = loadSessions(ctx, tag)
        if (list.isEmpty()) return 0
        var changed = 0
        val migrated = list.map { s ->
            if (s.titleSource != TitleSource.UNKNOWN) return@map s
            val generated = suggestTitleLike(ctx, tag, s.id)
            val looksAuto = s.title.isBlank() || (generated != null && generated == s.title)
            if (looksAuto) {
                changed++
                s.copy(titleSource = TitleSource.AUTO)
            } else s
        }
        if (changed > 0) saveSessions(ctx, tag, migrated)
        return changed
    }

    /**
     * 复算「若由系统起标题，会是什么」——与 ChatBridge.suggestTitle 同算法。
     *
     * 之所以在这里复算而不是复用 ChatBridge 的实现：那个函数在 :app，
     * :data 不能反向依赖它（见 AGENTS.md §2.2 依赖方向）。
     * 两处算法一旦分叉，迁移判据就会失准 —— 故此处紧贴其规则并注明同源。
     */
    private fun suggestTitleLike(ctx: Context, tag: String, sid: String): String? {
        val firstUser = loadMessages(ctx, tag, sid).firstOrNull { it.isUser }?.content ?: return null
        var t = firstUser.trim()
        if (t.startsWith("/skill ")) {
            val rest = t.removePrefix("/skill ").trim()
            val firstSpace = rest.indexOf(' ')
            val skillName = if (firstSpace >= 0) rest.substring(0, firstSpace) else rest
            val userMsg = if (firstSpace >= 0) rest.substring(firstSpace + 1).trim() else ""
            t = userMsg.ifEmpty { "/skill " + skillName }
        }
        val firstLine = t.lineSequence().firstOrNull { it.isNotBlank() } ?: return "新会话"
        return firstLine.trim().replace(Regex("\\s+"), " ").take(24)
    }

    /** 切换会话置顶状态并持久化。 */
    fun toggleSessionPinned(ctx: Context, tag: String, sid: String) {
        val updated = loadSessions(ctx, tag).map {
            if (it.id == sid) it.copy(pinned = !it.pinned) else it
        }
        saveSessions(ctx, tag, updated)
    }

    /**
     * 更新会话活跃时间（updatedAt=当前毫秒）并持久化。
     * OpenAI 本地会话创建时 updatedAt 为 0（列表显示「未知」），
     * 每次发消息后调用即可让列表时间恢复正常。
     */
    fun touchSession(ctx: Context, tag: String, sid: String) {
        val now = System.currentTimeMillis() / 1000.0
        val updated = loadSessions(ctx, tag).map {
            if (it.id == sid) it.copy(updatedAt = now) else it
        }
        saveSessions(ctx, tag, updated)
    }

    /** 会话是否存在（列表里有该 id）。 */
    fun hasSession(ctx: Context, tag: String, sid: String): Boolean =
        loadSessions(ctx, tag).any { it.id == sid }

    /**
     * 返回某会话本地消息文件的上次修改时间（Unix 秒）；无消息文件则返回 0.0。
     * 用于旧会话 updatedAt=0（列表显示「未知」）时回退出一个可读时间。
     */
    fun messageMtime(ctx: Context, tag: String, sid: String): Double =
        coordinatorFor(ctx, tag).lastModified(sid)

    /**
     * 列出某命名空间下**确实有消息日志**的会话 id（扫描 `Chat/<tag>/` 目录）。
     *
     * 用途：会话列表文件（`<tag>_sessions.json`）漏写或被覆盖时，仍能把会话从消息日志里找回来——
     * Web 自动化历史上就踩过：列表条目被写进了 OpenAI 命名空间，消息却留在自己的命名空间里，
     * 结果"会话页面没有会话"。
     *
     * 只读目录并检查消息文件；[deleteSession] 会连目录一起删，所以不会把已删除的会话复活。
     */
    fun sessionIdsWithMessages(ctx: Context, tag: String): List<String> = runCatching {
        File(chatRoot(ctx), tag).listFiles()
            ?.filter { it.isDirectory }
            // ⚠️ 目录名是**去掉 tag- 前缀**的裸 id（见 [sessionDir] / JsonlPersistenceBackend），
            // 而消息文件名是 `${tag}_msg_<完整 sid>.json`。这里必须把前缀补回去再判存在性：
            // 用裸目录名去拼文件名，永远是「文件不存在」→ 每个会话都被判为没有消息，
            // 于是「列表条目缺失时从消息日志找回」这条兜底**从来没生效过**，
            // 列表文件一旦被覆盖，会话就再也回不到界面上（磁盘目录和消息其实都还在）。
            ?.map { "$tag-${it.name}" }
            ?.filter { messageMtime(ctx, tag, it) > 0.0 }
            ?.sorted()
            ?: emptyList()
    }.getOrDefault(emptyList())

    /**
     * 清空某后端的全部本地会话数据：会话列表 + 所有单会话消息 + 续聊锚点小文件 + Token 请求流水
     * + 各会话目录（含 Workspace）。仅删除 [tag] 命名空间（`Chat/<tag>/` 与 `Chat/<tag>_sessions.json`），
     * 不影响其他后端。
     */
    fun clearAll(ctx: Context, tag: String) {
        runCatching { sessionsFile(ctx, tag).delete() }
        runCatching { File(chatRoot(ctx), tag).deleteRecursively() }
        // 该后端的会话全没了，外置目录整棵删掉（与 Chat/<tag> 同级生命周期）。
        runCatching { File(File(ctx.filesDir, SHRINK_ROOT), tag).deleteRecursively() }
        // 丢弃该后端的游标状态，避免残留指向已删除文件的陈旧游标。
        synchronized(coordinatorsLock) { coordinators[tag]?.reset() }
    }
}

/** 易变段槽位快照（下标 + 正文）：进程重启后 seed 重铺时按它把易变段插回原位。 */
@kotlinx.serialization.Serializable
data class VolatileSlotSnapshot(
    val index: Int = 0,
    val content: String = "",
)
