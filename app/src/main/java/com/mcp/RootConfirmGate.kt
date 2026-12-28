package com.mcp

import android.content.Context
import com.mcp.ptc.PtcCancellation
import com.mcp.ptc.PtcCancelledException
import com.mcp.ptc.UserInputClock
import com.mcp.toolbox.errorResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * `run_root` 的**用户授权闸门**。
 *
 * 从 [ChatBridge] 抽出来的原因：这个闸门有独立的生命周期、独立的台账、独立的失败语义。
 * 塞在 `executeToolAsync` 里会让那个本就 6000 行的函数再长一截，而且它要用的能力
 * （弹窗 emit、挂起账目、等待用户决定）没有一样是「执行工具」该关心的。
 *
 * 职责边界——**只做这三件事**，其余一律交还调用方：
 *  1. 判定这次工具结果是不是一条 root 授权请求；
 *  2. 弹窗、等待用户决定；
 *  3. 批准则真正执行命令，拒绝 / 超时则给出被拒文案。
 *
 * **刻意不做**落盘、发 `tool_call` 事件、complete 结果 deferred：那三件是所有工具的公共出口，
 * 调用方拿到结果后走常规出口即可。闸门自己再做一遍就成了同一段代码的第二个副本，
 * 日后改「工具卡片怎么记」必然只改一处。
 *
 * 三个执行入口（同一份逻辑，绝不各写一遍）：
 *  - [authorize]：模型**直调** `run_root` 时用，返回 `Outcome?` 供调用方并入常规出口；
 *  - [authorizePtc]：**程序内子调用** `tools.run_root(...)` 时用（经 [com.mcp.ptc.PtcRootConfirmBridge]），
 *    返回最终结果文本——程序侧永远见不到授权请求载荷；
 *  - [submit]：前端提交用户决定。
 *
 * @param context Android 上下文（只用于执行 root 命令；由组合根注入，不自己取全局）。
 * @param emitConfirm 向前端发 `root_confirm` 事件。**从任意线程调用都安全**——
 *   下游 `pushToWebView` 自带 Looper 检查，非主线程时走 `post` 投递。
 *   这点是必需的：三个入口分别在工具协程、Rhino ptc-js 线程、共享 IO 池上运行，
 *   若要求调用方自己切主线程，第三个入口（JsEngine 的 runBlocking）很容易漏掉。
 * @param onAwaitChange 会话「球在用户手里」状态变化通知（会话列表动画转黄 / 转回）。
 */
internal class RootConfirmGate(
    private val context: Context,
    private val emitConfirm: suspend (String, JSONObject) -> Unit,
    private val onAwaitChange: (String) -> Unit,
) {

    /**
     * 一次待授权的记录。
     *
     * 记 [sid] 而不只是 callId：会话被删除时要**只**取消该会话的挂起，
     * 不能连带把别的会话正在等的授权一起撤掉——那等于凭空替用户拒绝了别人的命令。
     */
    private class Pending(val sid: String, val deferred: CompletableDeferred<Boolean>)

    /**
     * 待授权台账，按 callId 索引。
     *
     * 用 [ConcurrentHashMap] 而非 `LinkedHashMap` + `synchronized`：本类的方法可能从
     * 工具协程、JS 桥线程、Web 桌面端 HTTP 线程并发进入，而要加锁的只有「登记 / 取走 / 遍历」
     * 这几微秒——等待的那几秒**不持锁**（登记完就把表项交出去了）。
     */
    private val pending = ConcurrentHashMap<String, Pending>()

    /**
     * 授权结果。
     *
     * @param result  已是**工具结果文本**（执行输出或 [rootDeniedResult]），不是原始 stdout。
     * @param denied  true = 未获授权（用户拒绝），调用方应把工具卡片标红。
     */
    data class Outcome(val result: String, val denied: Boolean)

    /**
     * 模型**直调**路径的入口：若 [rawResult] 是授权请求则弹窗等授权，否则返回 null。
     *
     * 返回 null = 「本次不涉及授权，原样继续」。调用方据此决定要不要改写工具结果，
     * 不必自己再判一次前缀——同一判据写两遍迟早会不一致，这正是本方法存在的另一个理由。
     *
     * @param sid 发起会话；为空时**按拒绝处理**而不是放行：无处弹窗 ≠ 可以执行。
     */
    suspend fun authorize(rawResult: String, sid: String?): Outcome? {
        if (!isConfirmRequest(rawResult)) return null
        val req = parseRequest(rawResult)
        if (sid.isNullOrEmpty() || req.command.isBlank()) {
            LogStore.w(TAG, "无法弹窗授权（sid=" + (sid ?: "null") + ", command 长度=" + req.command.length + "），按拒绝处理")
            return Outcome(rootDeniedResult(), denied = true)
        }
        val outcome = runAuthorization(sid, req)
        return Outcome(outcome, denied = false)
    }

    /**
     * **程序内子调用**路径的入口（`tools.run_root(...)`）：返回**最终结果文本**。
     *
     * 与 [authorize] 的差别只有一处，但至关重要：这里**永不返回原始载荷**。
     * 程序里 `const r = tools.run_root({...})` 拿到的是执行输出或被拒文案——
     * 它像调用了一个会等待的同步函数，完全不需要知道「授权」这件事的存在。
     *
     * 前一版只在模型直调路径拦截，PTC 程序内调用（**默认模式**）无人拦截，
     * 载荷原样回传给程序，表现为模型收到一段 JSON 而界面毫无反应。
     *
     * @param sid 由 PTC 执行链显式透传的会话 id（见 [com.mcp.ptc.PtcRootConfirmBridge]）。
     */
    suspend fun authorizePtc(payloadJson: String, sid: String?): String {
        val req = parseRequest(payloadJson)
        if (sid.isNullOrEmpty() || req.command.isBlank()) {
            LogStore.w(TAG, "程序内 root 调用无法弹窗授权（sid=" + (sid ?: "null") + "），按拒绝处理")
            return rootDeniedResult()
        }
        return runAuthorization(sid, req)
    }

    /**
     * 闸门本体：登记 → 弹窗 → 等决定 → 执行（或给被拒文案）。
     *
     * 两个入口共用，保证「直调与程序内调用的授权语义逐字一致」——
     * 分开写则迟早出现「手机端弹窗要注解、桌面端不用」这类漂移。
     */
    private suspend fun runAuthorization(sid: String, req: Request): String {
        val callId = "root-" + UUID.randomUUID()
        val deferred = CompletableDeferred<Boolean>()
        pending[callId] = Pending(sid, deferred)
        // 登记「本会话正在等用户决定」：会话列表的黄灯动画与导航入口抖动都读它。
        //
        // 必须**在通知之前**自增：onAwaitChange 触发的 Tabs 刷新是同步读该计数的，
        // 先通知后自增的话那一轮读到 0，黄灯要等下一次刷新才亮——表现为「亮了一下又灭」。
        // 用计数而非布尔：同一会话可能同时有多个待授权（比如程序里连发两条 run_root），
        // 布尔在第一条被拒时会误清掉第二条的等待态。
        markAwaiting(sid, +1)
        // 会话列表「球在用户手里」的黄灯 + 汉堡按钮抖动，与 ask_user 走同一条通知。
        onAwaitChange(sid)
        // 开始计时：**从弹窗发出这一刻起**算「等用户」，并从工具超时预算里扣除。
        // 放在 emitConfirm 之前而不是之后：两者之间隔着一次 WebView post，
        // 那点时间差会让「等待时长」比用户实际看到弹窗的时刻略晚一点，
        // 累积下来 run_code 可能先于用户决定到达超时。
        UserInputClock.beginWait()
        try {
            emitConfirm(
                sid,
                JSONObject().apply {
                    put("id", callId)
                    put("command", req.command)
                    put("reason", req.reason)
                    put("timeout_sec", req.timeoutSec)
                },
            )
            if (!awaitDecision(sid, deferred)) {
                LogStore.i(TAG, "用户拒绝授权 root 命令: sid=$sid")
                return rootDeniedResult()
            }
            return withContext(Dispatchers.IO) {
                // 审计记「模型自己给的理由」而非用户填的字：用户此时只点了一个「允许」，
                // 真正的决策依据是模型写下的 reason，事后追溯要看的是它。
                runCatching { executeRootApproved(context, req.command, req.timeoutSec, req.reason) }
                    .getOrElse { e -> errorResult("已授权但执行失败: " + (e.message ?: e::class.simpleName)) }
            }
        } finally {
            UserInputClock.endWait()
            // 顺序与进入时对称：先清计数再通知。若反过来，Tabs 刷新时仍读到 1，
            // 黄灯要等下一次刷新才灭——和进入时「亮一下又灭」是同一个毛病。
            markAwaiting(sid, -1)
            onAwaitChange(sid)
            pending.remove(callId)
        }
    }

    /**
     * 增减某会话「正在等用户决定」的计数（供 [ChatBridge.isAwaitingUserInput] 与
     * [ChatBridge.hasAwaitingUserInputExcept] 读取 → 会话列表黄灯 + 导航入口抖动）。
     *
     * 刻意**不自己数 [pending]**：`pending` 按 callId 索引且会被 [submit] / [cancelFor] 提前移除，
     * 「表里有没有这个 sid」需要每次 O(n) 扫一遍才能得到，而 UI 是每次刷新都读。
     * 单独维护一个计数，读就是 O(1) 的 [AtomicInteger.get]。
     *
     * @param delta +1 进入等待，-1 退出等待。
     */
    private fun markAwaiting(sid: String, delta: Int) {
        // peekState 而非实例的 state()：后者会刷新 lastAccessAt，
        // 而这里是后台协程在写，不该让「有个 root 在等」看起来像「用户刚看过这个会话」。
        val st = ChatBridge.peekState(sid) ?: return
        st.awaitingRootConfirm.addAndGet(delta)
        // 兜底：异常路径下若计数被减到负数（理论上不该发生），钳回 0——
        // 负数会让判定函数里的 `> 0` 判false，表现为「明明在等却不变黄」，极难排查。
        if (st.awaitingRootConfirm.get() < 0) st.awaitingRootConfirm.set(0)
    }

    /**
     * 等用户决定，**分片轮询**而非裸 `await()`；**没有超时**。
     *
     * 为什么必须轮询（这是实测踩过的坑，ask_user 那边同样如此）：
     * 程序内调用走 JsEngine 的 `runBlocking`，整段同步跑在一条 **ptc-js 线程**上。
     * 裸 `await()` 一旦挂起，那条线程就被永久占死——Rhino 的指令观察者再也跑不到检查点，
     * [PtcCancellation] 形同虚设。表现为「用户没点、也没点停止，程序永远不返回，
     * 停止按钮按不动」。分片轮询每 [POLL_INTERVAL_MS] 醒一次查取消。
     *
     * **刻意不设超时**：root 命令的代价高、用户要读命令原文再决定，3 分钟自动拒绝
     * 等于「用户还没想清楚就被系统替他拒绝」。等待时长由 [UserInputClock] 从**弹窗发出那一刻**
     * 起算并从工具超时预算里扣除，所以长时间等待不会让 run_code 自己到点超时——
     * 不需要「超时」这层保护。用户想中止随时可以点停止（取消仍生效）。
     *
     * @return `true` = 用户批准（注解已记录）；`false` = 用户拒绝。
     * @throws PtcCancelledException 用户点了停止——必须穿透，让程序终止而不是当拒绝处理。
     */
    private suspend fun awaitDecision(sid: String, deferred: CompletableDeferred<Boolean>): Boolean {
        while (true) {
            if (PtcCancellation.isRequested(sid)) {
                throw PtcCancelledException()
            }
            val answer = withTimeoutOrNull(POLL_INTERVAL_MS) { deferred.await() }
            if (answer != null) return answer
        }
    }

    /**
     * 提交用户决定（由 `@JavascriptInterface` 的 `submitRootConfirm` 调用）。
     *
     * @param approved true = 点「允许执行一次」；false = 点「拒绝」。
     * @return true = 已处理；false = 找不到待授权项（会话已被删除/停止，或重复提交）。
     */
    fun submit(callId: String, approved: Boolean): Boolean {
        val rec = pending.remove(callId) ?: run {
            LogStore.w(TAG, "未找到待授权的 root 请求（可能已取消）: callId=$callId")
            return false
        }
        onAwaitChange(rec.sid)
        rec.deferred.complete(approved)
        return true
    }

    /**
     * 取消某会话全部待授权（会话删除 / 用户停止时调用）。
     *
     * 用 `cancel()` 而非 `complete("")`：前者让等待方抛 CancellationException、走各自的收敛路径；
     * 后者会被 [runAuthorization] 当成「用户明确拒绝」——用户点「停止」不该被记成一次拒绝决定。
     *
     * @return 被取消的条数，供调用方决定要不要刷新会话列表动画。
     */
    fun cancelFor(sid: String?): Int {
        val target = sid ?: return 0
        val hit = pending.entries.filter { it.value.sid == target }
        // 先 remove 再 cancel：反过来的话，[runAuthorization] 的 finally 会与本次 remove 撞车，
        // 虽然 ConcurrentHashMap 扛得住并发 remove，但留着让读者怀疑是否有竞态。
        hit.forEach { pending.remove(it.key) }
        hit.forEach { runCatching { it.value.deferred.cancel() } }
        return hit.size
    }

    /** 仅供诊断：当前待授权条数。 */
    val pendingCount: Int get() = pending.size

    /**
     * 授权请求里的字段。
     *
     * @param reason **模型自己写的执行理由**，原样显示在弹窗里让用户判断。
     *   要它必填是有意的：让模型在动手前先说清目的，用户才能真正判断该不该批准。
     *   早期版本让用户在弹窗里手填注解，实测是纯负担——用户并不知道该写什么，
     *   只能写「允许」两个字，信息量为零；而模型本来就知道自己为什么需要这条命令。
     */
    private class Request(val command: String, val reason: String, val timeoutSec: Long)

    companion object {
        private const val TAG = "ROOT_AUTH"

        /**
         * 等待决定的轮询间隔（毫秒）。与 `PTC_ASK_POLL_MS` 同量级：
         * 足够及时（停止按钮 200ms 内生效），又不会把等待变成忙轮询。
         */
        private const val POLL_INTERVAL_MS = 200L

        /**
         * 授权请求载荷前缀。
         *
         * ⚠️ **末尾没有右花括号**，这不是笔误：真实载荷是
         * `{"action":"root_confirm","command":...,"timeout_sec":N}`，
         * `action` 之后是逗号而非 `}`。带上 `}` 的话 `startsWith` 永远为 false，
         * 闸门代码在跑但判据从不成立——表现为「载荷原样透传给程序、界面毫无反应」，
         * 且没有任何报错。（这个坑踩过一次。`ASK_USER_ACTION_PREFIX` 同为无右花括号。）
         *
         * 载荷构造见 `rootConfirmRequest`，两边必须同步；`RootCommandAuthTest`
         * 里有「判据必须命中真实载荷」一条钉死它。
         *
         * 用**转义字符串**而非 raw string：raw string 写 `..."""}` 时，结尾那 4 个引号
         * 会被解析成「结束符 + 字面引号」，内容多出一个 `"`，判据反而不命中。
         * 这个坑和上面那个 `}` 是同一类——**肉眼读不出来，只有跑测试才发现**。
         */
        const val ROOT_CONFIRM_PREFIX = "{\"action\":\"root_confirm\""

        /**
         * 载荷判据：直调与程序内两条路径共用，避免同一前缀写两遍后漂移。
         *
         * **不能只靠 `startsWith`**：`{"action":"root_confirm_all"}` 也以本前缀开头，
         * 纯前缀匹配会把任何未来叫 `root_confirm_*` 的动作误判成授权请求——
         * 误判的后果是任意工具的正常输出被拉去弹 root 授权窗。
         * 故额外要求前缀之后紧跟分隔符（逗号或空白），即 action 的值确实**到此为止**。
         */
        fun isConfirmRequest(payload: String): Boolean {
            val s = payload.trimStart()
            if (!s.startsWith(ROOT_CONFIRM_PREFIX)) return false
            // 前缀已消耗完，剩下的第一个字符决定 action 值是否真的结束。
            val next = s.getOrNull(ROOT_CONFIRM_PREFIX.length)
            return next == null || next == ',' || next.isWhitespace()
        }

        private fun parseRequest(payloadJson: String): Request {
            val payload = runCatching { JSONObject(payloadJson) }.getOrElse { JSONObject() }
            return Request(
                command = payload.optString("command", ""),
                reason = payload.optString("reason", "").ifBlank { "（模型未提供执行理由）" },
                timeoutSec = payload.optLong("timeout_sec", 30L).coerceIn(1, 3600),
            )
        }
    }
}