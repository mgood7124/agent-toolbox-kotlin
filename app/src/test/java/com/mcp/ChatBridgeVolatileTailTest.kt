package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **易变段的摆放契约**（源码契约）。
 *
 * ## 用户的原话
 *
 * 「变的内容只发变的那一句就好了，而且我也不想让你全部都发，如果说你每轮都发的话，
 *   那这个消耗是很恐怖的。」
 *
 * ## 为什么必须钉住
 *
 * 破坏了**没有任何功能症状**：会话照常能聊、答案照常正确，只是每轮都在为重发同一坨
 * payload 付全价，或者一次变形就让后面几万 token 的缓存全部作废。
 * [ChatBridge] 需要 Android Context 才能构造，纯 JVM 单测起不来，所以只能在源码层断言。
 *
 * ## 演进（这版断言的依据）
 *
 * 易变段走过三版：
 *  1. 每轮「摘旧 + 追加」→ 位置每轮漂移，一轮就从漂移点断一次缓存（20ab58e7，28%~36%）；
 *  2. 「固定在下标 1、原地替换」→ 内容没变时稳，但**一变**就把 msg[1] 之后的历史整段
 *     废掉（oa-df43cc5a seq 3487：命中 39936 → 9472，一轮白付 48000 token）；
 *  3. 现在：**变了就追加到缓冲末尾**，旧消息留在原地（前缀继续命中），没变化一个字不发
 *     （`renderVolatileParts` 的 sent 快照）。本测试钉的就是第 3 版。
 */
class ChatBridgeVolatileTailTest {

    private val src: String by lazy {
        listOf(
            "src/main/java/com/mcp/ChatBridge.kt",
            "app/src/main/java/com/mcp/ChatBridge.kt",
        ).map(::File).first { it.exists() }.readText()
    }

    private fun bodyOf(signature: String, nextMarker: String = "\n    private fun "): String {
        val start = src.indexOf(signature)
        assertTrue("应能找到 $signature", start >= 0)
        val end = src.indexOf(nextMarker, start + signature.length)
            .takeIf { it > 0 } ?: src.length
        return src.substring(start, end)
    }

    @Test
    fun `逐段比对只渲染变化段`() {
        val body = bodyOf("private fun renderVolatileParts(")
        assertTrue(
            "必须按段名比对快照，没变的段要跳过",
            body.contains("if (sent[p.name] == p.text) continue"),
        )
        assertTrue("必须把发出去的段写回快照", body.contains("sent[p.name] = p.text"))
    }

    @Test
    fun `一段都没变时不动缓冲`() {
        // 空增量早退在 syncVolatileSection（rewriteVolatileInPlace 只是它的别名入口）。
        val body = bodyOf("private fun syncVolatileSection(")
        assertTrue(
            "没有变化必须提前返回，不能拿占位去覆盖上一条",
            body.contains("if (delta.isBlank())"),
        )
        assertTrue("空增量必须 return，不能往下走插消息", body.contains("return"))
        assertFalse(
            "不许再用占位覆盖上一条 —— 那是模型真正需要的内容",
            body.contains("VOLATILE_PLACEHOLDER"),
        )
    }

    @Test
    fun `易变段变了追加到缓冲末尾而不是原地替换`() {
        // 真机 oa-df43cc5a seq 3486→3487：变化段（插件段 23207 字）把 msg[1] 整条换掉，
        // 命中从 39936 掉到 9472（只剩 instructions），一轮白付 48000 token。
        // 追加到末尾只付新段自己那点 token，旧消息还在原地（前缀继续命中）。
        val body = bodyOf("private fun syncVolatileSection(")
        // 首份基线放系统头、之后变化只追加到末尾的规则在 emitVolatile 里（纯函数可单测）。
        assertTrue(
            "落位统一走 emitVolatile",
            body.contains("VolatileSlotReinsert.emitVolatile(list, delta)"),
        )
        assertFalse("不许在下标 1 原地插入（会废掉其后全部历史）", body.contains("list.add(1,"))
        assertFalse("不许在系统里挪动旧易变段（会顶掉后面整段历史）", body.contains("removeAt("))
        assertFalse(
            "不许退回「只看末尾那条」的判据 —— 易变段不在末尾时它每轮都会再插一条",
            body.contains("val last = list.lastOrNull()"),
        )
    }

    @Test
    fun `seed 路径同样只发变化段`() {
        val body = bodyOf("private fun appendVolatileSection(")
        assertFalse("seed 路径不许 clear 整份缓冲", body.contains(".clear()"))
        assertTrue(
            "seed 路径必须复用同一条落位逻辑（否则位置规则各写一半）",
            body.contains("syncVolatileSection(st, sid)"),
        )
    }

    @Test
    fun `记忆索引不得嵌在首条 system 里`() {
        // 真机 oa-94aa2c12, seq 1789→1791：存一条记忆让首条 system 从 27075 涨到 27091
        // （+16 字节），其后 59438 token 的历史整段失去缓存，该轮命中率 14.7%。
        // 因此出站前必须把索引段切出来单独成条 —— 这段断言钉住切分函数的三个要点。
        val body = bodyOf("private fun splitVolatileOutOfSystemHead(")
        assertTrue("要有索引标题常量做判据", src.contains("MEMORY_INDEX_MARKER"))
        assertTrue("切分必须用 indexOf 找位置", body.contains("text.indexOf(MEMORY_INDEX_MARKER)"))
        assertTrue(
            "切完要追加成独立 system 消息",
            body.contains("com.mcp.llm.ChatMessage(role = \"system\", content = tail)"),
        )
        assertTrue("要把新内容同步进快照，否则下一轮判不出位置", body.contains("st.volatileContent = tail"))
        // 幂等：没有标记时必须原样返回同一个列表（绝大多数轮次走这条，不该复制）。
        assertTrue("没有标记要原样返回", body.contains("return msgs"))
    }

    @Test
    fun `稳定前缀塌缩要在发请求前告警`() {
        // 冷启动首轮（seq 1790）首条 system 从 27075 掉到 3877，只剩记忆索引，
        // 插件段整块消失 —— 这类事故只能靠「发请求前比对上一轮」发现，
        // 事后归因（prefixFingerprint）要等 usage 回来才知道。
        val body = bodyOf("private fun warnIfStablePrefixCollapsed(")
        assertTrue("要留上一轮快照做基准", body.contains("st.lastStableSystem"))
        assertTrue("阈值判据：跌到 60% 以下", body.contains("head.length * 10 >= prev.length * 6"))
        assertTrue("要指出丢了哪几段", body.contains("丢失段"))
    }

    @Test
    fun `出站口必须调用前缀校正`() {
        // 唯一出站口上做一次校正，比在组包器里猜哪一半漏了可靠。
        assertTrue("openAIRequest 必须走易变段出站校正", src.contains("volatileOutboundSurface(promptMessages, sid)"))
        assertTrue("切分与去重都在校正里", src.contains("dedupeVolatileSlotsOutbound(splitVolatileOutOfSystemHead(msgs, sid), sid)"))
        assertTrue("必须同时做塌缩告警", src.contains("warnIfStablePrefixCollapsed(st, sid, stable)"))
        assertTrue("重放用的 refresher 也要用校正后的快照", src.contains("LLMRequest(stable, tools, cfg"))
    }

    @Test
    fun `续聊路径也要等上一轮的缓存写完`() {
        // 用户提问轮有 dynamicGapMs 的轮间等待；长会话里绝大多数轮次是工具续聊
        // （continueOpenAI），它此前只读设置项 task_interval_sec（用户会给 0）。
        // 真机 oa-df43cc5a：<1s 间隔的轮次 18% ≥1k 未命中，1~2.5s 只有 8%。
        assertTrue("要有缓存写入下界 helper", src.contains("private fun cacheWriteGapMs(st: SessionState): Long"))
        assertTrue(
            "续聊路径的等待要取 max(任务间隔, 缓存写入下界)",
            src.contains("continuationDelayMs = maxOf(taskIntervalMs, cacheWriteGapMs(st))"),
        )
        val body = bodyOf("private fun cacheWriteGapMs(")
        assertTrue("已够间隔就该是 0", body.contains("coerceAtLeast(0L)"))
        // 时间戳必须**每个流结束都记**：只在「本轮正常收尾」才记的话，工具续聊链中间那些轮
        // 的 lastRequestCompletedAt 是旧值 → wait 恒为 0，下界等于没加。
        val i = src.indexOf("private suspend fun handleDone(")
        assertTrue("应能找到 handleDone", i >= 0)
        val head = src.substring(i, minOf(i + 1500, src.length))
        assertTrue(
            "handleDone 入口要记 lastRequestCompletedAt（每个流结束都记）",
            head.contains("st.lastRequestCompletedAt = System.currentTimeMillis()"),
        )
    }

    @Test
    fun `seed 重铺后易变段按原位插回而不是搬到末尾`() {
        // 真机 oa-29dd552b seq 4173→4174：冷启动首轮 [system, 记忆索引, user] 被重铺成
        // [system, user, 记忆索引]（同一份索引从下标 1 搬到下标 2）→ 整轮 0 命中
        //（10637 token 全价）。所以重铺前后必须把易变段放回**原下标**。
        assertTrue("重铺前要先快照旧缓冲", src.contains("val oldSurface = st.openAIMessages.toList()"))
        assertTrue(
            "也要快照已发快照（插回后内容没变就不再重发）",
            src.contains("val oldSentParts = HashMap(st.sentVolatileParts)"),
        )
        assertTrue(
            "重铺后要按原位插回",
            src.contains("reinsertVolatileAtOldSlots(st, sid, oldSurface, oldSentParts)"),
        )
        val body = bodyOf("private fun reinsertVolatileAtOldSlots(")
        assertTrue("方案由纯函数算（可单测）", body.contains("VolatileSlotReinsert.plan(oldSurface, st.openAIMessages)"))
        assertTrue("空方案就什么都不做（退回旧行为）", body.contains("if (slots.isEmpty()) return false"))
        assertTrue("落回缓冲", body.contains("VolatileSlotReinsert.apply(st.openAIMessages, slots)"))
        assertTrue("恢复已发快照", body.contains("st.sentVolatileParts.putAll(oldSentParts)"))
    }

    @Test
    fun `缓存未知的一轮不得清掉形状基线`() {
        // 真机 oa-2351928d：seq 13458 上游没报缓存字段（cacheHit=-1），旧写法
        // `session?.lastCacheShape = shape` 把基线覆盖成 null → 下一轮 13463 只能报
        // no_baseline（既丢归因，也丢 shortfall64 → 自适应写入等待失去输入）。
        // 基线只在本轮缓存计数有效时才推进。
        assertTrue(
            "形状基线只在有效时推进",
            src.contains("if (shape != null) {") && src.contains("session?.lastCacheShape = shape"),
        )
        assertFalse(
            "不许无条件覆盖基线（cache=-1 时会把上一轮形状清掉）",
            src.contains("else null\n            session?.lastCacheShape = shape"),
        )
    }

    @Test
    fun `每个请求出口都要摘掉重复的易变段`() {
        // 真机 oa-314432d3：请求里出现 [user, system, assistant, user, system, …]，
        // 同一份「工作目录 / 记忆索引」（4195 字，与 volatile 快照逐字节相同）在历史中间
        // 反复出现，模型把它当对话内容，答非所问；seq 2 就已有两条 assistant「1」。
        // 只修 syncVolatileSection 不够：缓冲里**已经堆了多份**，必须每个出口都过一道闸。
        assertTrue("要有出站去重的入口", src.contains("private fun volatileOutboundSurface("))
        val body = bodyOf("private fun volatileOutboundSurface(")
        assertTrue(
            "先去重再按位置校正（顺序不能反：切出索引后才有重复候选）",
            body.contains("dedupeVolatileSlotsOutbound(splitVolatileOutOfSystemHead(msgs, sid), sid)"),
        )
        // 四个出口（提问轮 / 续聊轮 / 两个刷新器）都必须走这条，不能只修一条路径。
        val n = Regex("volatileOutboundSurface\\(").findAll(src).count()
        assertTrue("出口数应 ≥ 5（1 处定义 + 4 处调用），实际 $n", n >= 5)
        assertFalse(
            "不许有调用方绕过出站闸直接切 system 段",
            Regex("(?<!fun )splitVolatileOutOfSystemHead\\(").findAll(src).count() > 1,
        )
    }

    @Test
    fun `降级截断与溢出恢复也要清易变段快照`() {
        // 两条非正常压缩路径同样把 system 易变段从缓冲摘掉；不清快照就永久丢段。
        val fallback = bodyOf("private fun fallbackTruncate(")
        assertTrue("降级截断后要清 sentVolatileParts", fallback.contains("st.sentVolatileParts.clear()"))
        assertTrue("降级截断后要清 volatileContent", fallback.contains("st.volatileContent = \"\""))
        val overflow = bodyOf("private suspend fun forceCompactForOverflow(")
        assertTrue("溢出恢复 apply 也要清 sentVolatileParts", overflow.contains("st.sentVolatileParts.clear()"))
        assertTrue("溢出恢复 apply 也要清 volatileContent", overflow.contains("st.volatileContent = \"\""))
    }
}
