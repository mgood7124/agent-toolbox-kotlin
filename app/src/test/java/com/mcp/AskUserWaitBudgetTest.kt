package com.mcp

import com.mcp.ptc.UserInputClock
import com.mcp.ptc.withUserWaitAwareTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * ask_user「等待用户回答」不计超时预算的契约测试。
 *
 * 这条规则是产品决定，不是实现细节：**从调用到弹窗投递**这段照常计入 run_code 预算，
 * **弹窗出现后**用户思考多久都不算（用户想了 5 分钟不该被系统判成「工具执行超时」）。
 * root 授权链早就按同一取舍实现（无超时 + 从弹窗起算，见 RootCommandAuthTest），
 * 但 ask_user 这条链曾经被一个**朴素的** withTimeoutOrNull(180s) 罩住——内层记账的「冻结」
 * 被外层照常扣掉，等于没冻结。用户表现为「我什么都没干，它却不等了」。
 *
 * 这里分两半锁：
 *  1. 行为：真的跑一遍 withUserWaitAwareTimeout，证明等待时长被扣除（纯 Kotlin，无 Android 依赖）；
 *  2. 契约：源码级断言 awaitUserInput 用的是等待感知版本、且 beginWait 早于 emitStream，
 *     防止以后被换回朴素的 withTimeoutOrNull（这类漂移没有任何运行期报错）。
 */
class AskUserWaitBudgetTest {

    private fun src(path: String, module: String = "app"): String {
        val candidates = listOf(File("src/$path"), File("../$module/src/$path"))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源文件 $path（尝试过: ${candidates.joinToString { it.path }}）")
        return f.readText(Charsets.UTF_8)
    }

    private val runCodeTool = src("main/java/com/mcp/ptc/RunCodeTool.kt")
    private val chatBridge = src("main/java/com/mcp/ChatBridge.kt")

    @Before
    fun resetClock() {
        UserInputClock.reset()
    }

    /**
     * 行为：等待时长被扣除后，净执行时间才是判超时的依据。
     *
     * 用真实时钟而非 mock：被测逻辑（墙钟 - 累计等待）本身就是时间差运算，
     * mock 掉时钟等于把被测代码替换掉。耗时只断言「量级正确」，不卡紧。
     */
    @Test
    fun `等待时长从预算中扣除`() = runBlocking {
        val budgetMs = 1_500L
        // 先等 2.2 秒「用户思考」，再干 0.3 秒「净执行」。
        // 若等待照常计入，墙钟 2.5s > 1.5s 预算 → 返回 null（超时）；
        // 等待被正确扣除后，净执行 0.3s < 1.5s → 必须返回结果而非 null。
        val result = withUserWaitAwareTimeout(budgetMs) {
            UserInputClock.beginWait()
            Thread.sleep(2_200L)
            UserInputClock.endWait()
            Thread.sleep(300L)
            "answer"
        }
        assertTrue("等待 2.2s 不应吃掉 1.5s 预算（实际返回 $result）", result == "answer")
    }

    /** 行为：没有用户等待时，超时照常生效——否则就成了一块挡不住程序卡死的橡皮。 */
    @Test
    fun `无等待时超时仍生效`() = runBlocking {
        val result = withUserWaitAwareTimeout(300L) {
            Thread.sleep(1_500L)
            "answer"
        }
        assertTrue("无用户等待时超预算应返回 null（实际 $result）", result == null)
    }

    /** 契约：等待感知包装必须仍在，且不能被换回朴素 withTimeoutOrNull。 */
    @Test
    fun `ask_user 等待走用户等待感知超时`() {
        assertTrue(
            "awaitUserInput 应使用 withUserWaitAwareTimeout（等待时长须从预算扣除）",
            runCodeTool.contains("withUserWaitAwareTimeout(ASK_USER_WAIT_TIMEOUT_MS)"),
        )
        assertTrue(
            "awaitUserInput 不得退回朴素的 withTimeoutOrNull（那会把用户思考时间照扣）",
            !runCodeTool.contains("withTimeoutOrNull(ASK_USER_WAIT_TIMEOUT_MS)"),
        )
    }

    /**
     * 契约：beginWait 必须早于 emitStream——等待时长要覆盖「弹窗投递」这一段。
     * 与 RootConfirmGate 同约定；放反了会让记账起点略晚于用户实际看到弹窗的时刻。
     */
    @Test
    fun `等待计时从弹窗发出那一刻起算`() {
        val beginAt = chatBridge.indexOf("UserInputClock.beginWait()")
        val emitAt = chatBridge.indexOf("emitStream(sid, \"ask_user\"")
        assertTrue("未找到 beginWait", beginAt >= 0)
        assertTrue("未找到 ask_user 的 emitStream", emitAt >= 0)
        assertTrue("beginWait 应早于 emitStream", beginAt < emitAt)
        assertTrue(
            "beginWait / endWait 应成对（否则累计值永不归零，后续调用的预算会被永久放大）",
            chatBridge.contains("UserInputClock.endWait()"),
        )
    }
}
