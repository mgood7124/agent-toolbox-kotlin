package com.mcp.memory

import android.content.Context
import com.mcp.LogStore
import com.mcp.core.memory.MemoryItem
import com.mcp.data.LocalStore
import com.mcp.core.chat.ChatSession
import com.mcp.core.chat.ChatMessage as SessionMessage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 每日回忆的**取数**层：找出某一天的会话、把单个会话拼成给模型的摘录。
 *
 * 回忆的执行方式是**一次普通对话**：由 [com.mcp.SessionFragment.createRecallCarrier]
 * 为**每个源会话**建一个独立的临时载体会话，把任务作为用户消息发进去，模型自己调
 * `mind_save` 落库。自动触发时不开窗口、跑完即删（过程写进 [RecallProcessLog]，
 * 结果在记忆库里）；只有手动点按钮才打开窗口让用户看过程。
 *
 * 一次只处理**一个**会话：把当天所有会话拼成一份大摘录会让长会话互相挤占，
 * 也无法回答「哪个会话还没处理」。批量推进的状态在 [RecallRun]。
 *
 * 曾经还有一条旁路 —— 这里直调模型做「逐会话压缩 + 汇总」，再由 `RecallCommitter.commit`
 * 写库。它没有任何调用点，且一旦恢复就会与主链路双写同一天记忆，已整体删除。
 */
object MemoryRecall {

    /** 回忆会话的标题前缀。既是**载体**的命名规则，也是「不要再把它自己当素材」的排除判据。 */
    const val TITLE_PREFIX = "每日回忆 "

    /** 回忆条目统一带的标签：筛选 chip、幂等判据、注入名额都认它。 */
    const val RECALL_TAG = "回忆"

    data class DaySession(
        val id: String,
        val title: String,
        val messages: List<SessionMessage>,
    )

    private const val MAX_SESSIONS = 40
    private const val MAX_MESSAGES_PER_SESSION = 80
    private const val MAX_CONTENT_CHARS = 30000
    private const val MAX_MSG_CHARS = 1200

    /**
     * N 天前的日期标签（0 = 今天）。
     *
     * 用「当前时刻减去整数天」而不是 `LocalDate`：项目 minSdk 低于 26，
     * java.time 不一定可用；中国无夏令时，减 86400000 毫秒不会跨错日期。
     */
    fun dateLabel(daysAgo: Int = 0, now: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            .format(Date(now - daysAgo.toLong() * 24L * 60 * 60 * 1000))

    fun todayLabel(now: Long = System.currentTimeMillis()): String = dateLabel(0, now)

    /**
     * 昨天的日期标签。
     *
     * 自动回忆处理的是**昨天**而不是今天：打开 App 通常在早上，当天还没聊几句，
     * 压出来的总结半天就过时；昨天已经收官，内容完整且不会再变。
     */
    fun yesterdayLabel(now: Long = System.currentTimeMillis()): String = dateLabel(1, now)

    fun carrierTitle(dateLabel: String): String = TITLE_PREFIX + dateLabel

    /** 某天有哪些**可回忆**的会话 id（只读会话列表，不读消息，用于判断「还欠不欠作业」）。 */
    fun daySessionIds(context: Context, dateLabel: String): List<String> {
        val tag = LocalStore.backendTag(com.mcp.deepseek.AuthPrefs(context).getBackend())
        val all = runCatching { LocalStore.loadSessions(context, tag) }.getOrDefault(emptyList())
        return daySessionIdsIn(all, dateLabel)
    }

    /**
     * 同 [daySessionIds]，但复用**已经读到内存的**会话列表。
     *
     * 自动回忆要连查好几天（昨天 → 最多回溯 7 天），一天读一次 sessions.json
     * 就是 7 次全量解析，而这段逻辑跑在主线程的 onResume 里。
     */
    fun daySessionIdsIn(all: List<ChatSession>, dateLabel: String): List<String> =
        all.asSequence()
            .filter { !it.title.startsWith(TITLE_PREFIX) }
            .filter { dateOf(it) == dateLabel }
            .sortedByDescending { it.updatedAt }
            .take(MAX_SESSIONS)
            .map { it.id }
            .toList()

    /** 会话归属哪一天（按最后更新时间）。 */
    private fun dateOf(s: ChatSession): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            .format(Date((s.updatedAt * 1000).toLong()))

    /**
     * 一条记忆是不是「某天的每日回忆」。
     *
     * 判据刻意宽松：模型写正文时格式并不稳定（`日期：` / `**日期**：` / 半角冒号都见过），
     * 严格等值匹配会让「同日替换」失效、同一天越点越堆。这里只要求
     * 「tags 里有含『回忆』的标签」且「正文前 120 字出现过该日期」。
     */
    fun isRecallItemOf(item: MemoryItem, dateLabel: String): Boolean {
        val tagged = item.tags.any { it.contains(RECALL_TAG) }
        if (!tagged) return false
        return item.content.take(120).contains(dateLabel)
    }

    /** 找出某一天有活动的会话及其消息（本地读盘，无网络）。 */
    fun collectDay(context: Context, dateLabel: String): List<DaySession> {
        // 只扫**当前后端**的会话目录：OpenAI 后端 → oa/，DeepSeek 后端 → ds/。
        // 混扫会把另一套后端的历史也回忆进来，等于把用户没在用那份数据也算进今天的总结。
        val tag = LocalStore.backendTag(com.mcp.deepseek.AuthPrefs(context).getBackend())
        LogStore.i("RECALL", "collectDay(" + dateLabel + ") 扫描目录 tag=" + tag)
        val out = ArrayList<DaySession>()
        val all = runCatching { LocalStore.loadSessions(context, tag) }.getOrDefault(emptyList())
        val candidates = all
            // 回忆会话自己是**载体**：里面躺着上几轮的完整任务文本，再当素材喂一遍
            // 会逐日膨胀（第二天回忆时读到的是昨天那张 3 万字的表）。
            .filter { !it.title.startsWith(TITLE_PREFIX) }
            .filter { dateOf(it) == dateLabel }
            .sortedByDescending { it.updatedAt }
            .take(MAX_SESSIONS)
        for (s in candidates) {
            val msgs = runCatching { LocalStore.loadMessages(context, tag, s.id) }.getOrDefault(emptyList())
                .filter { it.toolCall == null && it.content.isNotBlank() }
                .takeLast(MAX_MESSAGES_PER_SESSION)
            if (msgs.isNotEmpty()) {
                LogStore.i("RECALL", "命中会话 " + s.title + "（" + msgs.size + " 条消息, tag=" + tag + "）")
                out.add(DaySession(s.id, s.title.ifBlank { s.id }, msgs))
            }
        }
        return out
    }

    /**
     * 拼出**单个**会话给模型的输入。
     *
     * 超长时保留**头 + 尾**，砍中间：旧实现是顺序拼接、一超限就 return ——
     * 结果是「只保留最早的 3 万字」，而回忆真正要提炼的决定 / 结论 / 踩坑
     * 几乎都在会话末尾。头段留给模型认识背景，尾段保证它看得到结论。
     */
    fun transcript(session: DaySession): String {
        val lines = session.messages.map { m ->
            val role = if (m.isUser) "用户" else "助手"
            role + "：" + m.content.replace(Regex("\\s+"), " ").take(MAX_MSG_CHARS)
        }
        val total = lines.sumOf { it.length + 1 }
        if (total <= MAX_CONTENT_CHARS) return lines.joinToString("\n")
        val headBudget = MAX_CONTENT_CHARS / 4
        val tailBudget = MAX_CONTENT_CHARS - headBudget
        val head = StringBuilder()
        for (l in lines) {
            if (head.length + l.length + 1 > headBudget) break
            head.append(l).append('\n')
        }
        val tailLines = ArrayList<String>()
        var tailLen = 0
        for (l in lines.asReversed()) {
            if (tailLen + l.length + 1 > tailBudget) break
            tailLines.add(l)
            tailLen += l.length + 1
        }
        return head.toString() + "…[中间省略 " + (total - head.length - tailLen).coerceAtLeast(0) +
            " 字]…\n" + tailLines.asReversed().joinToString("\n")
    }

    /** 该会话被截掉了多少（给状态行提示用，空串表示完整）。 */
    fun truncationOf(session: DaySession): String {
        val parts = ArrayList<String>()
        if (session.messages.size >= MAX_MESSAGES_PER_SESSION) {
            parts.add("只取最近 " + MAX_MESSAGES_PER_SESSION + " 条")
        }
        // 字符口径必须与 [transcript] 一致：按「压空白后、单条封顶」估算，
        // 否则会出现「提示说完整、实际被砍了一半」的误导。
        val chars = session.messages.sumOf { m ->
            (m.content.replace(Regex("\\s+"), " ").length.coerceAtMost(MAX_MSG_CHARS) + 8)
        }
        if (chars > MAX_CONTENT_CHARS) parts.add("超长，已保留头尾")
        return parts.joinToString("，")
    }
}
