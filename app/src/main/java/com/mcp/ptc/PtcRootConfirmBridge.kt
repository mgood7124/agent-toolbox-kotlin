package com.mcp.ptc

import com.mcp.LogStore
import com.mcp.rootDeniedResult
import com.mcp.toolbox.ToolCallException
import kotlinx.coroutines.CancellationException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * `run_root` 授权请求的**程序内子调用**桥（与 [PtcAskUserBridge] 同构）。
 *
 * 为什么必须存在：`run_root` 的 handler 在未获授权时只产出一段
 * `{"action":"root_confirm",...}` 字符串，它**不是**给模型看的结果，而是给宿主看的请求。
 * PTC 有三条执行路径（模型直调 / JsEngine 程序内 / PtcBridge 程序内），
 * 每条都各自拦截这种「请求型」结果——漏掉任何一条，那条路径上的请求就会
 * **原样变成工具结果回给程序或模型**。表现为模型收到一段莫名其妙的 JSON、
 * 而用户界面毫无反应。本桥补的就是 JsEngine / PtcBridge 这两条。
 *
 * 与 [PtcAskUserBridge] 同样的两个设计（照抄是有意的，两者的约束完全相同）：
 *  - **注册表**而非单值：进程内可同时存活多个 ChatBridge（手机桥 + Web 桌面桥），
 *    单值会让后注册的挤掉先注册的；
 *  - **sid 由调用方显式传入**：调用点与处理点分处不同线程，期间可能有别的会话在跑，
 *    反查全局拿到的会是「最后一个 bind 的」而非发起方。
 *
 * 与 ask_user 的一处**关键差异**：[awaitAuthorization] 永远返回非空。
 * ask_user 无处理器时返回 null 是安全的（原始载荷仍是一段合法的提问结构，
 * 程序看到也能理解）；而 root 请求载荷一旦透传给程序，模型会以为「命令已提交」，
 * 实际上一行都没跑——那是**静默的谎报**。因此这里无处理器即按拒绝处理，
 * 让「没有 UI」等于「不执行」，与 `RootConfirmGate` 里 sid 为空时的策略一致。
 */
object PtcRootConfirmBridge {

    private const val TAG = "ROOT_AUTH"

    /**
     * 处理器表。入参（会话 id，root_confirm 载荷 JSON），返回**最终工具结果文本**
     * （执行输出或被拒文案）；返回 null 表示「本实例不处理这个会话」。
     */
    private val handlers = CopyOnWriteArrayList<suspend (String?, String) -> String?>()

    fun register(h: suspend (String?, String) -> String?) { handlers.addIfAbsent(h) }

    fun unregister(h: suspend (String?, String) -> String?) { handlers.remove(h) }

    /** 仅供诊断：已注册的处理器数。 */
    val handlerCount: Int get() = handlers.size

    /**
     * 弹窗等用户授权，返回**最终结果文本**（执行输出或被拒文案）。
     *
     * 永不返回 null，也永不返回原始 `root_confirm` 载荷——见本文件 KDoc 的差异说明。
     * 调用方因此可以直接 `res = bridge.awaitAuthorization(...)`，
     * 不需要「拿不到就回退成透传」的分支（那个分支正是本 bug 的成因）。
     *
     * 异常处理照 [PtcAskUserBridge.awaitUserInput] 的规则：控制流异常必须穿透，
     * 否则用户点了停止、程序却拿着载荷或拒绝文案继续跑。
     */
    suspend fun awaitAuthorization(sessionId: String?, payloadJson: String): String {
        for (h in handlers) {
            val out = try {
                h(sessionId, payloadJson)
            } catch (e: CancellationException) {
                // 协程取消：run_code 被取消失效，绝不能吞成 null。
                throw e
            } catch (e: PtcCancelledException) {
                // 用户点了停止：抛到 JsDispatchBridge 转成可读错误并终止程序。
                throw e
            } catch (e: ToolCallException) {
                // 工具级失败：同样要穿透，否则程序会把拒绝当成正常结果。
                throw e
            } catch (e: Throwable) {
                // 该实例自身出错（如会话已销毁后的竞态）：跳过，让其余实例有机会。
                null
            }
            if (out != null) return out
        }
        LogStore.w(TAG, "无实例处理 root 授权请求（已注册处理器 " + handlers.size + " 个），按拒绝处理")
        return rootDeniedResult()
    }
}