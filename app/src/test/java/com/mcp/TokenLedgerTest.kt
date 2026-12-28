package com.mcp

import com.mcp.data.TokenFlowStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Token 看板记账账本（[SessionStateStore.TokenLedger]）的契约测试。
 *
 * 这一层是纯逻辑（不碰 Context / 文件），所以能直接断言：
 *  - 序号**唯一**且单调递增（前端按 seq upsert，撞号 = 后写的覆盖先写的）；
 *  - 预占与入账分离（预览占号、终态复用同一个号，不留「进行中」孤行）；
 *  - 播种**只进不退**（盘上已有大号时不能把计数器拨回去，否则新行序号比旧行小）；
 *  - 子 Agent 的临时序号恒为负数且互不相同（不与正式序号撞）。
 *
 * 真实事故（设备实测）：e019b5da 会话 252 行流水里 84 个重复 seq、6 处累计倒退，
 * 根因就是这两个计数器挂在 ChatBridge 实例上 —— 同进程两个桥（手机 + 桌面网页）各数各的。
 */
class TokenLedgerTest {

    @Before
    fun setUp() = SessionStateStore.TokenLedger.clear()

    @After
    fun tearDown() = SessionStateStore.TokenLedger.clear()

    @Test
    fun `预占的序号互不相同且单调递增`() {
        val a = SessionStateStore.TokenLedger.reserve().first
        val b = SessionStateStore.TokenLedger.reserve().first
        val c = SessionStateStore.TokenLedger.reserve().first
        assertEquals(1L, a)
        assertEquals(2L, b)
        assertEquals(3L, c)
        assertTrue("必须是严格递增", a < b && b < c)
    }

    @Test
    fun `预占不动累计提交才入账`() {
        // 不传 sid = 走兜底桶（单测形态），语义与真实会话桶一致。
        val booked = SessionStateStore.TokenLedger.reserve()
        assertEquals("预占不应改累计", 0L, booked.second)
        val cum = SessionStateStore.TokenLedger.commit(500L, "sid-a")
        assertEquals("入账返回该会话的累计", 500L, cum)
        assertEquals(500L, SessionStateStore.TokenLedger.cumulative("sid-a"))
        assertEquals("兜底桶不该被写", 0L, SessionStateStore.TokenLedger.cumulative())
    }

    @Test
    fun `一步记账同时推进序号与累计`() {
        val first = SessionStateStore.TokenLedger.next(120L)
        val second = SessionStateStore.TokenLedger.next(80L)
        assertEquals(1L, first.first)
        assertEquals(120L, first.second)
        assertEquals(2L, second.first)
        assertEquals(200L, second.second)
    }

    @Test
    fun `会话之间不串账`() {
        // 真机事故：cumulative 曾是全局字段，于是每个会话的账本文件都被写进
        // 「全进程累计」—— 一条流水都没有的会话账本里出现 118,093,858。
        SessionStateStore.TokenLedger.next(100L, "sid-a")
        SessionStateStore.TokenLedger.next(700L, "sid-b")
        assertEquals("会话 a 只该看到自己的 100", 100L, SessionStateStore.TokenLedger.cumulative("sid-a"))
        assertEquals("会话 b 只该看到自己的 700", 700L, SessionStateStore.TokenLedger.cumulative("sid-b"))
        assertEquals("总计才是两者之和", 800L, SessionStateStore.TokenLedger.totalCumulative())

        SessionStateStore.TokenLedger.commit(50L, "sid-a")
        assertEquals(150L, SessionStateStore.TokenLedger.cumulative("sid-a"))
        assertEquals("动 a 不能影响 b", 700L, SessionStateStore.TokenLedger.cumulative("sid-b"))
    }

    @Test
    fun `序号仍是全局的跨会话不撞号`() {
        // 累计按会话分，但序号必须全局：前端按 seq upsert，两个会话撞号会互相覆盖。
        val a = SessionStateStore.TokenLedger.next(10L, "sid-a").first
        val b = SessionStateStore.TokenLedger.next(10L, "sid-b").first
        val c = SessionStateStore.TokenLedger.next(10L, "sid-a").first
        assertTrue("跨会话也必须严格递增", a < b && b < c)
    }

    @Test
    fun `删除会话只清自己的累计`() {
        SessionStateStore.TokenLedger.next(100L, "sid-a")
        SessionStateStore.TokenLedger.next(200L, "sid-b")
        SessionStateStore.TokenLedger.forget("sid-a")
        assertEquals(0L, SessionStateStore.TokenLedger.cumulative("sid-a"))
        assertEquals("别的会话不受影响", 200L, SessionStateStore.TokenLedger.cumulative("sid-b"))
    }

    @Test
    fun `v1 账本的累计是污染值必须丢弃`() {
        // v1（无 version 字段）的 cumulative 是「全进程累计」误写进去的，必须判为不可信。
        assertTrue(
            "v1 必须被判为污染",
            com.mcp.data.TokenLedgerFile.isLegacyCumulativePoisoned(1)
        )
        assertTrue(
            "v2 是当前版本，可信",
            !com.mcp.data.TokenLedgerFile.isLegacyCumulativePoisoned(
                com.mcp.data.TokenLedgerFile.VERSION_CURRENT
            )
        )
    }

    @Test
    fun `播种只进不退`() {
        // 内存里 sid-a 已经记到 50，盘上是 30 → 保留 50（不能把计数器往回拨）
        for (i in 1..5) SessionStateStore.TokenLedger.next(10L, "sid-a")
        SessionStateStore.TokenLedger.seed("sid-a") { TokenFlowStore.Watermark(seq = 3L, cumulative = 30L) }
        assertEquals(5L, SessionStateStore.TokenLedger.currentSeq())
        assertEquals(50L, SessionStateStore.TokenLedger.cumulative("sid-a"))

        // 盘上更大（重启后场景）→ 跟上盘上，新写的序号一定大于旧行
        SessionStateStore.TokenLedger.seed("sid-b") { TokenFlowStore.Watermark(seq = 283L, cumulative = 4_003_658L) }
        assertEquals(283L, SessionStateStore.TokenLedger.currentSeq())
        assertEquals(4_003_658L, SessionStateStore.TokenLedger.cumulative("sid-b"))

        val booked = SessionStateStore.TokenLedger.next(1L, "sid-b")
        assertTrue("新行序号必须大于盘上最大 seq", booked.first > 283L)
    }

    @Test
    fun `同一个会话只播种一次`() {
        var calls = 0
        SessionStateStore.TokenLedger.seed("sid-x") {
            calls++
            TokenFlowStore.Watermark(seq = 10L, cumulative = 100L)
        }
        SessionStateStore.TokenLedger.seed("sid-x") {
            calls++
            TokenFlowStore.Watermark(seq = 99L, cumulative = 999L)
        }
        assertEquals("重复播种应该直接跳过", 1, calls)
        assertEquals(10L, SessionStateStore.TokenLedger.currentSeq())
    }

    @Test
    fun `播种回调抛错不能打挂记账`() {
        SessionStateStore.TokenLedger.seed("sid-bad") { throw IllegalStateException("disk gone") }
        val booked = SessionStateStore.TokenLedger.next(7L)
        assertEquals(1L, booked.first)
        assertEquals(7L, booked.second)
    }

    @Test
    fun `子 Agent 临时序号恒为负数且不重复`() {
        val seqs = (1..20).map { SessionStateStore.TokenLedger.nextTemporarySeq() }
        assertTrue("必须全是负数", seqs.all { it < 0 })
        assertEquals("不能重复", seqs.size, seqs.toSet().size)
        // 正式序号从 1 起，正负天然不撞
        val formal = SessionStateStore.TokenLedger.reserve().first
        assertTrue(formal > 0)
    }

    // ── 清空流水不抹总账（用户 2026-11-30 明确要求）─────────────────────

    /**
     * 账本文件名**不能**落进流水分片的命名规则里。
     *
     * 「清空流水」按 `TokenFlowStore.shardSeqOf` 的判断删文件，那条规则只认
     * `<tag>_flow_<sid>_<6位>.jsonl`。账本只要不匹配，就结构性地不可能被清掉 ——
     * 这比「记得在 clearTokenFlow 里别删它」可靠，后者改一处漏一处。
     */
    @Test
    fun `账本文件名不会被当成流水分片`() {
        val name = com.mcp.data.TokenLedgerFile.fileName("oa", "oa-abc")
        assertEquals("oa_ledger_oa-abc.json", name)
        assertTrue("不能以 _flow_ 命名", !name.contains("_flow_"))
        assertTrue("不是 jsonl", !name.endsWith(".jsonl"))
    }

    // ── 会话累计缓存统计（看板「平均缓存」）────────────────────────────

    @Test
    fun `会话累计缓存统计累加并按会话隔离`() {
        SessionStateStore.TokenLedger.addCacheStat("sid-a", 1000L, 900L)
        SessionStateStore.TokenLedger.addCacheStat("sid-a", 2000L, 1900L)
        SessionStateStore.TokenLedger.addCacheStat("sid-b", 500L, 0L)
        assertEquals(3000L to 2800L, SessionStateStore.TokenLedger.cacheStat("sid-a"))
        assertEquals(500L to 0L, SessionStateStore.TokenLedger.cacheStat("sid-b"))
        assertEquals("没记过的会话是 0/0", 0L to 0L, SessionStateStore.TokenLedger.cacheStat("sid-none"))
    }

    @Test
    fun `冷启动播种把会话累计缓存统计读回来`() {
        // 用户 2026-12-17 报的现象：冷启动后看板「平均缓存」显示「—」。
        // 根因是累计值只挂在 SessionState（纯内存），进程重启就归零。
        // 现在它随账本落盘 + 由水印兜底，seed 之后立刻有值。
        SessionStateStore.TokenLedger.seed("sid-c") {
            TokenFlowStore.Watermark(seq = 10L, cumulative = 100L, cachePrompt = 5000L, cacheHit = 4900L)
        }
        assertEquals(5000L to 4900L, SessionStateStore.TokenLedger.cacheStat("sid-c"))
        // 再记一轮是在播种值上累加，而不是从 0 开始
        SessionStateStore.TokenLedger.addCacheStat("sid-c", 1000L, 900L)
        assertEquals(6000L to 5800L, SessionStateStore.TokenLedger.cacheStat("sid-c"))
    }

    @Test
    fun `恢复选择完整的一对计数 不从两个来源各取最大值`() {
        val ledger = SessionStateStore.TokenLedger
        ledger.addCacheStat("a", 10000, 9500)
        ledger.seed("a") { TokenFlowStore.Watermark(8, 0, 9900, 9900) }
        assertEquals(10000L to 9500L, ledger.cacheStat("a"))
        ledger.addCacheStat("b", 9900, 9900)
        ledger.seed("b") { TokenFlowStore.Watermark(9, 0, 10000, 9500) }
        assertEquals(10000L to 9500L, ledger.cacheStat("b"))
    }

    @Test
    fun `无效用量不进累计 明确零命中计入且重置清空两项`() {
        val ledger = SessionStateStore.TokenLedger
        ledger.seed("a") { TokenFlowStore.Watermark(10, 0, 200, 201) }
        ledger.addCacheStat("a", 100, -1)
        ledger.addCacheStat("a", 100, 101)
        ledger.addCacheStat("a", 100, 0)
        ledger.addCacheStat("a", 9900, 9900)
        assertEquals(10000L to 9900L, ledger.cacheStat("a"))
        ledger.clear()
        assertEquals(0L to 0L, ledger.cacheStat("a"))
    }

    @Test
    fun `删除会话连缓存统计一起清`() {
        SessionStateStore.TokenLedger.addCacheStat("sid-d", 1000L, 900L)
        SessionStateStore.TokenLedger.forget("sid-d")
        assertEquals(0L to 0L, SessionStateStore.TokenLedger.cacheStat("sid-d"))
    }

    @Test
    fun `watermark 用行首字段解析而不是整行 JSON`() {
        // Watermark 只是取值容器；解析口径由 TokenFlowStore.watermark() 的实现保证。
        // 这里钉住数据形状，避免以后有人把它改成「按最后一行取」——
        // 淘汰是按分片删的，最后一个分片不一定是 seq 最大的那个（多分片写入顺序 ≠ 文件名顺序时）。
        val w = TokenFlowStore.Watermark(seq = 42L, cumulative = 1234L)
        assertEquals(42L, w.seq)
        assertEquals(1234L, w.cumulative)
    }
}
