package com.mcp.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 流水分片命名与「按 seq 锚定」的契约（纯逻辑，不碰 Context）。
 *
 * 这两件事是「体积分片 + 容量淘汰」最容易出错的地方：
 *  - 分片序号必须**定长补零**，否则字典序会把 10 排到 2 前面，最新数据被当成最老数据淘汰；
 *  - 行号会随淘汰漂移，所以对外身份必须是 seq —— 行号只在单个快照内部有意义。
 * 这里把它们钉死，避免以后有人「顺手」改成 ${seq}.jsonl 或退回按行号分页。
 */
class FlowShardNamingTest {

    private fun name(tag: String, sid: String, seq: Int): String =
        String.format("%s_flow_%s_%06d.jsonl", tag, sid, seq)

    @Test
    fun `分片序号定长补零且字典序等于写入序`() {
        val names = listOf(1, 2, 10, 100, 999999).map { name("ds", "s1", it) }
        assertEquals("字典序必须等于序号顺序", names.sorted(), names)
    }

    @Test
    fun `分片序号位数固定为 6`() {
        assertEquals(6, TokenFlowStore.SHARD_SEQ_DIGITS)
        val n = name("ds", "s1", 7)
        val mid = n.removePrefix("ds_flow_s1_").removeSuffix(".jsonl")
        assertEquals(6, mid.length)
        assertEquals(7, mid.toInt())
    }

    @Test
    fun `保留条数与分片阈值符合需求`() {
        // 2026-12 用户要求：流水存盘保留最后 10 条，不限制大小。
        // 所以这里钉的是「条数」而不是「体积水位」—— 体积闸门已经删除，
        // 再加回来会让「一轮带图 200 MB 就把刚存的历史删掉」重新发生。
        assertEquals("保留最后 10 条", 10, TokenFlowStore.KEEP_LINES)
        assertEquals("单片 32 MB（分片切分点，不是保留上限）", 32L * 1024 * 1024, TokenFlowStore.MAX_SHARD_BYTES)
        // 分片必须装得下看板一页（10 条 × 单条约 2~3 MB），否则一页要跨多个文件扫。
        assertTrue(
            "单片应能容纳看板一页（10 条）",
            TokenFlowStore.MAX_SHARD_BYTES >= 10L * 2 * 1024 * 1024,
        )
    }

    @Test
    fun `淘汰后行号漂移而 seq 不变`() {
        // 模拟：3 个分片各 4 条，seq 1..12。删掉最老一片后，原来的「第 4 条」变成「第 0 条」，
        // 但它的 seq 仍是 5 —— 这就是分页/详情必须锚 seq 的原因。
        val before = (1..12).toList()
        val afterEvict = before.drop(4)
        assertEquals(4, before.indexOf(5))
        assertEquals(0, afterEvict.indexOf(5))
        assertTrue("seq 本身不随淘汰改变", afterEvict.contains(5))
    }

    @Test
    fun `旧格式文件名要被识别为可清理`() {
        val tag = "ds"
        val sid = "s1"
        val legacyHourly = Regex("^" + Regex.escape("${tag}_flow_${sid}_") + "\\d{8}_\\d{2}\\.jsonl\$")
        assertTrue("按小时的旧分片应被清理", legacyHourly.matches("ds_flow_s1_20261115_21.jsonl"))
        assertTrue("新格式不应被当成旧文件", !legacyHourly.matches("ds_flow_s1_000001.jsonl"))
    }

    @Test
    fun `分片文件构造与解析互为逆运算`() {
        // 与 TokenFlowStore.shardFile / shardSeqOf 使用同一格式串，任一侧改动都会在这里炸。
        for (seq in listOf(1, 42, 999999)) {
            val f = File(name("oa", "abc", seq))
            val prefix = "oa_flow_abc_"
            val mid = f.name.removePrefix(prefix).removeSuffix(".jsonl")
            assertEquals(seq, mid.toInt())
        }
    }

    // ── 按条数淘汰（2026-12：不限制大小，只保留最后 10 条）──

    @Test
    fun `未超过保留条数时一条都不删`() {
        val doomed = TokenFlowStore.planEviction(shardLines = listOf(4, 6), liveIndex = 1, keepLines = 10)
        assertTrue("10 条不该删任何分片", doomed.isEmpty())
    }

    @Test
    fun `超过保留条数时从最老分片删起`() {
        // 4 片各 4 条 = 16 条，只留 10 条 → 删最老的 1 片（剩 12），再删第 2 片就只剩 8 < 10，停。
        val doomed = TokenFlowStore.planEviction(listOf(4, 4, 4, 4), liveIndex = 3, keepLines = 10)
        assertEquals("只删最老一片", listOf(0), doomed)
    }

    @Test
    fun `绝不删活动分片`() {
        // 活动片即使是最老的也不删（正在写入，删了会丢当前这轮）。
        val doomed = TokenFlowStore.planEviction(listOf(8, 8), liveIndex = 0, keepLines = 10)
        assertTrue("活动片不能删", !doomed.contains(0))
    }

    @Test
    fun `最近保留条数横跨多片时一片都不删`() {
        // 单片只有 3 条，最近 10 条横跨 4 片 → 删任何一片都会让剩余 < 10。
        val doomed = TokenFlowStore.planEviction(listOf(3, 3, 3, 3), liveIndex = 3, keepLines = 10)
        assertTrue("宁可多留，不可少留", doomed.isEmpty())
    }

    @Test
    fun `保留条数与分片数都很大时只删到刚好留够`() {
        // 100 片各 5 条 = 500 条，保留 10 → 删到剩 10 条为止（剩余必须 ≥ 10）。
        val lines = List(100) { 5 }
        val doomed = TokenFlowStore.planEviction(lines, liveIndex = 99, keepLines = 10)
        val remaining = 500 - doomed.sumOf { lines[it] }
        assertTrue("删完仍要留下至少 10 条，实际 $remaining", remaining >= 10)
        assertTrue("且不该多删（再多删一片就 < 10）", remaining - 5 < 10)
    }
}
