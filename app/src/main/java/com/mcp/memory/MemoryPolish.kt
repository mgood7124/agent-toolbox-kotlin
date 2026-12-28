package com.mcp.memory

import android.content.Context
import com.mcp.core.memory.MemoryStore
import com.mcp.deepseek.AuthPrefs
import com.mcp.deepseek.OpenAIProfileConfig
import com.mcp.deepseek.MessageEvent
import com.mcp.llm.ChatMessage
import com.mcp.llm.LLMClientFactory
import com.mcp.llm.LLMConfig
import com.mcp.llm.LLMRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 「AI 优化」：把用户潦草的草稿重写成一条像样的记忆（正文 + 标题 + 标签）。
 *
 * 设计取舍：
 *  - **走用户自己的模型**（可指定档案），不内置小模型也不另配 key —— 同一份档案既管聊天也管这里，
 *    少一个需要用户理解的概念；
 *  - **失败不写库**：润色是可选增强，出错就退出并报错，绝不把半成品或原文悄悄替换掉；
 *  - **只信能解析的部分**：模型返回非法 JSON 时退回原文，并把标题/标签留空让界面侧兜底，
 *    而不是把模型的寒暄（「好的，我来帮你优化：」）混进正文。
 */
object MemoryPolish {

    /** 润色结果。title / tags 可以为空，界面侧会按正文兜底。 */
    data class Result(val title: String, val content: String, val tags: List<String>)

    private const val SYSTEM = """
你是记忆整理助手。把用户给出的草稿改写成一条**可以长期保存的记忆**。
要求：
1. 保留原意与所有关键事实（路径、命令、结论、偏好），不要添加草稿里没有的信息；
2. 语言精炼，去掉寒暄与口语填充词，必要时分点；
3. 标题不超过 30 字，概括这条记忆在讲什么；
4. 给 1~3 个标签（每个 2~6 字，名词性，不带 #）。
只输出一个 JSON 对象，格式：{"title":"...","content":"...","tags":["..."]}
不要输出任何解释、不要用代码围栏包裹。
"""

    /**
     * 润色草稿。
     *
     * @param profileId 指定用哪份模型档案；null = 跟随当前激活档案。
     * @throws IllegalStateException 没有可用模型、或模型返回无法解析
     */
    suspend fun polish(context: Context, draft: String, profileId: String? = null): Result {
        val text = draft.trim()
        require(text.isNotEmpty()) { "正文为空" }
        return withContext(Dispatchers.IO) {
            val auth = AuthPrefs(context)
            val client = clientFor(auth, profileId)
            val request = LLMRequest(
                messages = listOf(
                    ChatMessage(role = "system", content = SYSTEM),
                    ChatMessage(role = "user", content = text.take(MemoryStore.MAX_CONTENT)),
                ),
                tools = null,
                // 温度 0.2：润色要稳定可复现，不要每次都换一种说法。
                config = LLMConfig(model = "", temperature = 0.2, maxTokens = 1024),
            )
            val sb = StringBuilder()
            var error: String? = null
            client.sendMessage(request).collect { ev ->
                when (ev) {
                    is MessageEvent.Content -> sb.append(ev.delta)
                    is MessageEvent.Error -> error = ev.throwable.message ?: ev.throwable.toString()
                    else -> {}
                }
            }
            error?.let { throw IllegalStateException(it) }
            parse(sb.toString(), text)
        }
    }

    /**
     * 解析模型输出：容忍代码围栏、前后废话；解析不出正文时退回原文。
     *
     * 退回原文而不是报错：用户最坏情况下拿到的是自己写的东西，而不是一条空记录。
     */
    internal fun parseForTest(raw: String, fallback: String): Result = parse(raw, fallback)

    internal fun parse(raw: String, fallback: String): Result {
        val json = extractJson(raw)
        if (json == null) return Result(title = "", content = fallback, tags = emptyList())
        val content = json.optString("content").trim()
        if (content.isEmpty()) return Result(title = "", content = fallback, tags = emptyList())
        val tags = ArrayList<String>()
        val arr = json.optJSONArray("tags")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val t = arr.optString(i).trim()
                if (t.isNotEmpty()) tags.add(t)
            }
        }
        return Result(
            title = json.optString("title").trim().take(40),
            content = content.take(MemoryStore.MAX_CONTENT),
            tags = MemoryStore.normalizeTags(tags),
        )
    }

    /** 从可能带围栏/寒暄的文本里抠出第一个 JSON 对象；抠不到返回 null。 */
    private fun extractJson(raw: String): JSONObject? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull()
    }

    /**
     * 取「润色用哪份模型」的客户端。
     *
     * LLMClientFactory.create(auth) 是**按 AuthPrefs 当前激活档案**构建客户端的，
     * 没有「指定档案建客户端」的入口。所以这里用「临时切激活档案 → 建客户端 → 立刻还原」
     * 的窗口式做法：窗口内只有本函数在跑（调用方是单个按钮点击），且**还原放在 finally**，
     * 即便建客户端抛异常也不会把用户的默认模型改掉。
     *
     * 为什么不复制一份 AuthPrefs：它只是 SharedPreferences 的包装，复制出来的实例读写同一份存储，
     * 并不会隔离出「另一份激活档案」。
     */
    private fun clientFor(auth: AuthPrefs, profileId: String?): com.mcp.llm.LLMClient {
        if (profileId.isNullOrBlank()) return LLMClientFactory.create(auth)
        val known = runCatching { auth.getOpenAIProfiles() }.getOrDefault(emptyList())
        // 档案已被删掉 → 跟随当前档案，不抛错：不该因为一个已删档案让润色不可用。
        if (known.none { it.id == profileId }) return LLMClientFactory.create(auth)
        val previous = auth.getActiveOpenAIProfileId()
        return try {
            auth.setActiveOpenAIProfileId(profileId)
            LLMClientFactory.create(auth)
        } finally {
            auth.setActiveOpenAIProfileId(previous)
        }
    }
}

/**
 * 润色输出的解析**单独抽成文件级函数**（而不是 object 的私有方法）：
 * 它是这条链路里唯一「纯逻辑」的部分（不碰网络、不碰 Android），
 * 放在顶层就能被桌面 JVM 单测直接调用 —— 模型返回什么形状的文本都有对应的断言。
 */
fun parsePolishOutput(raw: String, fallback: String): MemoryPolish.Result = MemoryPolish.parseForTest(raw, fallback)
