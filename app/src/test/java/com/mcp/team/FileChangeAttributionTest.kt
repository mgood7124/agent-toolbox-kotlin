package com.mcp.team

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 文件变动「归谁」的契约。
 *
 * 这条链要解决的问题：开了好几个团队时，改一个文件原来会在团队池里随机挑一条会话叫醒，
 * 于是 A 会话的队友改了代码、醒来的是 B；如果改动本来就来自子 Agent，子会话又永远不在
 * 候选池里 —— 要么叫错，要么谁都不叫。
 *
 * 锁三件事：
 * 1. 记归属与查归属走同一套路径归一（两侧各写一套必然查不到）；
 * 2. 过期归属必须失效（拿十分钟前的写盘当理由叫醒人只是噪音），且有上限不会无限长；
 * 3. 监视器的 flush 必须**先查归属**、子会话要上溯到父，查不到才退回团队池并说明来源未知。
 */
class FileChangeAttributionTest {

    @After
    fun tearDown() {
        FileChangeAttribution.clear()
    }

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d
    }

    private fun read(rel: String): String = File(repoRoot(), rel).readText()

    @Test
    fun `没有会话上下文时不编归属`() {
        FileChangeAttribution.clear()
        FileChangeAttribution.record("/tmp/whatever.kt")
        assertEquals("没有会话上下文就不该记任何归属", 0, FileChangeAttribution.size())
    }

    @Test
    fun `查不到的路径返回 null 而不是猜`() {
        FileChangeAttribution.clear()
        assertNull(FileChangeAttribution.lookup("/tmp/never-written.kt"))
    }

    @Test
    fun `路径归一对两种写法给出同一个键`() {
        val a = FileChangeAttribution.normalize("/data/x/../x/a.kt")
        val b = FileChangeAttribution.normalize("/data/x/a.kt")
        assertEquals("归一后应一致", a, b)
        assertNull("空串应返回 null", FileChangeAttribution.normalize("   "))
    }

    @Test
    fun `归属不因时间过期而失效`() {
        // 用户明确要求过：超时的归属不是噪音，而是「写了还没人管」的证据，
        // 更该看见。所以 lookup 默认不限年龄，表只靠条数上限防泄漏。
        val src = read("app/src/main/java/com/mcp/team/FileChangeAttribution.kt")
        assertTrue("归属表必须有上限", src.contains("MAX_ENTRIES"))
        assertTrue("不再有 TTL 常量（那会让老证据消失）", !src.contains("TTL_MS ="))
        assertTrue("默认不限年龄", src.contains("maxAgeMs: Long? = null"))
    }

    @Test
    fun `写文件的每个落盘口都记了归属`() {
        val src = read("app/src/main/java/com/mcp/FileTools.kt")
        val hits = Regex("FileChangeAttribution\\.record\\(").findAll(src).count()
        assertTrue("落盘口漏记归属（当前 " + hits + " 处）", hits >= 5)
    }

    @Test
    fun `查不到归属就不叫醒任何人`() {
        // 用户明确否掉过「查不到就退回团队池挑一条，并在正文里说明来源未知」：
        // 不是本团队写的改动，叫醒谁都没用，只是白烧一轮。
        val src = read("app/src/main/java/com/mcp/CodeWatch.kt")
        val flush = src.substringAfter("private fun flush(ctx: Context, now: Long)")
            .substringBefore("private fun latestWriteAt")
        assertTrue("flush 里要先查归属", flush.contains("FileChangeAttribution.lookup"))
        assertTrue("查不到必须直接返回，不叫醒", flush.contains("owners.isEmpty()"))
        assertTrue("子会话改动未上溯父会话", flush.contains("TeamRoot.wakeTargetOf"))
        assertTrue("不再退回团队池随机挑一条", !flush.contains("idleCandidate"))
        assertTrue("正文不许再出现「来源未知」式的兜底措辞", !src.contains("无法判断是谁改的"))
    }

    @Test
    fun `唤醒间隔可配置且默认 20 分钟`() {
        val src = read("app/src/main/java/com/mcp/CodeWatch.kt")
        assertTrue("默认值应为 20 分钟", src.contains("DEFAULT_COOLDOWN_MIN = 20"))
        assertTrue("间隔要可读", src.contains("fun cooldownMinutes("))
        assertTrue("间隔要可写", src.contains("fun setCooldownMinutes("))
        assertTrue("冷却判定要用配置值", src.contains("cooldownMinutes(ctx) * 60_000L"))
        // 设置页必须真的接上，否则「可配置」只是代码里的一句空话。
        val settings = read("app/src/main/java/com/mcp/SettingsFragment.kt")
        assertTrue("设置页未接间隔输入框", settings.contains("etCodeWatchInterval"))
        assertTrue("设置页未写回间隔", settings.contains("CodeWatch.setCooldownMinutes"))
    }

    @Test
    fun `监视配置能导出导入`() {
        // 只存 prefs 不算「可保存」：用户换机时走的是导出/导入，
        // 这两份 prefs 不在清单里就等于配置没被带走。
        val backup = read("app/src/main/java/com/mcp/ConfigBackup.kt")
        assertTrue("导出清单缺 code_watch（目录与间隔）", backup.contains("\"code_watch\""))
        assertTrue("导出清单缺 router_pulse（心跳总闸）", backup.contains("\"router_pulse\""))
        // 导入后必须按新值重开监视：否则本来关着的监视永远不会启动。
        val settings = read("app/src/main/java/com/mcp/SettingsFragment.kt")
        assertTrue("导入后未重启文件监视", settings.contains("CodeWatch.startIfConfigured"))
    }
}
