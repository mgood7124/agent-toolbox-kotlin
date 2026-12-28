package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「点停止后再次发送，却提示上一条信息尚未完成」——准备阶段停不掉的回归测试。
 *
 * 病征链路：发送入口拿到发送权（claimSend → isBusy=true）之后、真正起流
 * （streamLLM → StreamTaskManager 登记）之前，还有一整段准备期：
 * 附件转码 / 图片上传、补历史、上下文压缩摘要、请求构造。
 *
 * 这段窗口里：
 *  - st.streamJob 还是 null、StreamTaskManager 没有登记 → 老 stopStream 无从取消；
 *  - catch (e: Exception) 会把 CancellationException 一并吞掉（它是 IllegalStateException 子类）
 *    → 流水线「正常」继续往下发请求。
 * 两者叠加：用户点的停止被完全忽略，请求照发、isBusy 一直占着，
 * 紧接着再发就撞上「上一条消息尚未完成」。
 *
 * 修法三件套（逐条钉住）：
 *  1) SessionState.sendJob 登记整条准备期协程，stopStream 能取消它；
 *  2) 准备期与流收尾都按 roundEpoch 判归属，旧轮次不能误伤新一轮的 isBusy / stopped；
 *  3) 压缩相关的 catch (e: Exception) 前显式 rethrow CancellationException。
 */
class StopDuringPrepareTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private val bridge: String by lazy { src("src/main/java/com/mcp/ChatBridge.kt") }

    /** 取 [marker] 之后 [len] 字符的片段（源码文本断言用，避免为断言引入运行时依赖）。 */
    private fun block(from: String, marker: String, len: Int = 2200): String {
        val at = from.indexOf(marker)
        assertTrue("找不到片段: " + marker, at > 0)
        return from.substring(at, minOf(from.length, at + len))
    }

    // ── 1) 准备期协程必须可被停止看到并取消 ───────────────────────────────

    @Test
    fun `会话态登记了准备阶段协程句柄`() {
        assertTrue(
            "SessionState 缺少 sendJob：准备期（转码/上传/压缩）无句柄可取消，点停止等于没点",
            bridge.contains("@Volatile var sendJob: Job? = null"),
        )
    }

    @Test
    fun `发送流水线在启动前登记 sendJob`() {
        // launchSend 现在还负责「把本轮标记为流水线运行中 + 流结束时补做被推迟的播撒」，
        // 函数体变长，窗口同步放大（断言本身锚的是同一段函数）。
        val launch = block(bridge, "private fun launchSend(sid: String?, block: suspend () -> Unit)", 2600)
        assertTrue(
            "sendJob 必须在协程真正开跑**之前**登记（否则「launch → 赋句柄」窗口内点停止仍会丢）",
            launch.contains("CoroutineStart.LAZY"),
        )
        assertTrue("登记动作缺失", launch.contains("st.sendJob = job"))
        assertTrue("登记后必须启动", launch.contains("job.start()"))
    }

    @Test
    fun `stopStream 会取消准备阶段协程`() {
        // 签名在 743ed0b 之后多了一个 stopT0（打时间线用），窗口 1200 够不到函数末 -
        // 断言锚的是同一段函数，只按现签名取并放宽窗口。
        val stop = block(bridge, "private fun stopPrepareStage(st: SessionState, sid: String, stopT0: Long", 1600)
        assertTrue(
            "准备期停止必须 cancel sendJob，否则流水线跑完、请求照发、isBusy 一直占着",
            stop.contains("sendJob.cancel()"),
        )
        assertTrue(
            "sendJob 与 streamJob 都没有时要就地释放发送权，否则会话被永久卡在 busy",
            stop.contains("st.isBusy = false"),
        )
        // stopStream 因停止全链路打点（STOP 日志）与各后端分支而显著增长：
        // stopPrepareStage 调用在 2491 处、streamJob cancel 在 8074 处。窗口按现状放宽。
        val entry = block(bridge, "internal fun stopStream(sid: String)", 9000)
        assertTrue("stopStream 未调用 stopPrepareStage", entry.contains("stopPrepareStage(st, sid"))
    }

    @Test
    fun `停止守卫把 sendJob 也算在途`() {
        val entry = block(bridge, "internal fun stopStream(sid: String)", 2400)
        assertTrue(
            "守卫只看 isBusy 会在准备期（isBusy 已置位但无 streamJob）误判为无活跃流",
            entry.contains("st.sendJob == null"),
        )
    }

    // ── 2) 轮次代号：旧轮的收尾不得误伤新一轮 ─────────────────────────────

    @Test
    fun `claimSend 换代并清掉上一轮的停止标记`() {
        val claim = block(bridge, "private fun claimSend(st: SessionState): Boolean", 800)
        assertTrue(
            "新一轮必须自增 roundEpoch，旧轮收尾才能识别自己已被取代",
            claim.contains("st.roundEpoch++"),
        )
        assertTrue(
            "新一轮必须清 isStopping，否则上一轮的停止标记会把本轮请求直接拦下",
            claim.contains("st.isStopping = false"),
        )
    }

    @Test
    fun `起流前发现已被停止或已被取代就不发请求`() {
        // 窗口 3000 够不到 start 之前的这些守卫（roundEpoch@3489 / isStopping@3921 / abort@3958）
        val stream = block(bridge, "private fun streamLLM(", 6000)
        assertTrue(
            "起流前必须比对轮次代号，否则旧轮会绕过停止继续发请求",
            stream.contains("st.roundEpoch != roundEpoch"),
        )
        assertTrue(
            "起流前必须检查 isStopping，否则准备期的停止会被这一行无条件清掉",
            stream.contains("if (st.isStopping)"),
        )
        assertTrue(
            "放弃时必须走统一收尾（发 stopped + 释放发送权）",
            stream.contains("abortBeforeStream(st, streamSid)"),
        )
    }

    @Test
    fun `流收尾先比对轮次代号`() {
        val collectTail = block(
            bridge,
            "// stream.collect 正常完成（可能 SSE 流已读完），但用户可能已点击停止",
            900,
        )
        assertTrue(
            "collect 正常收尾未比对 roundEpoch：停掉旧轮又发新一轮后，旧轮会把新气泡也刷成已停止",
            collectTail.contains("st.roundEpoch != myEpoch"),
        )
        val catchTail = block(
            bridge,
            "} catch (e: Exception) {\n                    // 代号已变 = 停掉本轮后用户又发了新一轮",
            900,
        )
        assertTrue(
            "catch 收尾未比对 roundEpoch：旧轮异常会把新一轮的 isBusy 复位，放行第三条流",
            catchTail.contains("st.roundEpoch != myEpoch"),
        )
    }

    @Test
    fun `准备期失败收尾按 sendJob 归属判断`() {
        val failed = block(bridge, "private fun onSendFailed(sid: String?, e: Throwable, owns: Boolean)", 1200)
        assertTrue(
            "准备期收尾必须带归属校验：sendJob 已被新一轮顶掉时不得复位新一轮的 isBusy",
            failed.contains("if (!owns)"),
        )
        assertTrue(
            "被取消不得发 error：用户点完停止还会看到一条红色报错",
            failed.contains("e is CancellationException"),
        )
    }

    // ── 3) 压缩路径不得吞掉取消 ─────────────────────────────────────────

    @Test
    fun `压缩路径显式上抛 CancellationException`() {
        // 压缩函数已长到 ~10KB：catch(Exception) 在 8083、CancellationException 在 7643
        val compact = block(bridge, "private suspend fun compactOpenAIIfNeeded(", 12000)
        val catchIdx = compact.indexOf("} catch (e: Exception) {")
        assertTrue("压缩里仍有吞掉所有异常的兜底 catch", catchIdx > 0)
        val before = compact.substring(0, catchIdx)
        assertTrue(
            "CancellationException 会被 catch (e: Exception) 吞掉并降级截断，" +
                "流水线继续往下发请求 —— 这正是停止无效的成因",
            before.contains("catch (e: CancellationException)"),
        )
    }

    @Test
    fun `DeepSeek 前置压缩也上抛取消`() {
        val rot = block(bridge, "DeepSeek session rotation 触发", 2400)
        assertTrue(
            "session rotation 的压缩兜底会吞取消并「跳过 rotation」继续发请求",
            rot.contains("catch (e: CancellationException)"),
        )
    }

    // ── 4) 带附件入口：先占发送权，停止才看得见 ───────────────────────────

    @Test
    fun `带附件发送在转码之前就占用发送权`() {
        // 窗口要覆盖整个函数体（含末尾那次 innerSendMessage 调用）。
        // 函数体因附件预读/登记而变长，窗口同步放大：判据是**同一段函数里** claim 早于 launch，
        // 窗口截短会让断言退化成「找不到 claimLock = false」的假失败。
        val att = block(bridge, "internal fun sendMessageWithAttachmentsFor(", 9000)
        val claimAt = att.indexOf("claimSend(st)")
        val launchAt = att.indexOf("launchSend(sid0)")
        assertTrue("带附件入口未占用发送权", claimAt > 0)
        assertTrue("带附件入口未登记 sendJob", launchAt > 0)
        assertTrue(
            "发送权必须在转码/上传之前占用：那段时间 isBusy 为 false 时点停止会被守卫静默忽略",
            claimAt < launchAt,
        )
        assertTrue(
            "进入 innerSendMessage 时不能重复占用（必然 claim 失败）",
            att.contains("claimLock = false"),
        )
    }
}
