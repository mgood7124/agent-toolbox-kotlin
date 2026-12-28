package com.mcp.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 子 Agent / 后台任务终态 → **自动唤醒父会话**。
 *
 * 为什么要它（对齐 deepseek-harness）：harness 的父级结束通知**驱动父级生成最终答案**——
 * 父级 runtime 收到通知就继续跑，用户不需要再说一句话。我们此前只有「结果躺在收件箱，
 * 等用户下一轮才拼进去」，于是「委派不阻塞」只是把阻塞从工具调用挪到了「等下一轮」，
 * 用户若不再发言，子 Agent 的结果永远不出现在对话里。
 *
 * 三条硬约束：
 * 1. **只在该会话空闲时唤醒**（由 [ChatBridge] 侧判定 isBusy / claimSend）：
 *    用户正在生成时插一轮会把消息搅乱（claimSend 也会拒绝）。
 * 2. **唤醒内容是运行时的自述，不是用户发言**：用 [AUTO_WAKE_PREFIX] 标记，
 *    让用户界面能区分「这是子 Agent 完成触发的自动续跑」与「用户真的说了这句话」，
 *    也让模型知道这不是用户的新指令。
 * 3. **失败不静默**：自动唤醒是锦上添花，异常绝不能影响子 Agent 自身的结果交付
 *    （结果已经在收件箱里，用户下一轮仍能看到）；但**丢了必须留下痕迹**——
 *    早先 listeners 为空时直接 return，既不打日志也不计数，于是「为什么模型没被叫醒」
 *    在事后完全无法定位。现在请求数与落地数分开计，空监听也记一条 WARN。
 */
object AgentAutoWake {

    /**
     * 自动续跑的前缀。用户界面据此标注「自动」，模型据此知道这不是用户指令。
     *
     * 措辞刻意不写死「子 Agent」：这条通路同时服务后台任务（async_task_*）。
     * 早先写成「[子Agent完成自动续跑]」，一个 bash 任务结束也顶着「子 Agent」的头衔，
     * 模型会顺着这个词去查子 Agent 状态，白白绕一圈。
     */
    /** 后台任务回执的叫醒提示（唯一来源；前端按同一串字识别）。 */
    const val AUTO_WAKE_PREFIX = "[后台任务回报] "

    /**
     * 旧前缀，**只为识别存量**：历史会话里已经落下过这种开头的唤醒消息。
     * 前端两串都认，否则老消息会被当成用户气泡画出来。
     */
    const val LEGACY_AUTO_WAKE_PREFIX = "[子Agent完成自动续跑] "

    /**
     * 唤醒监听者。返回 true 表示「我接了这次唤醒」——一次唤醒只派发给第一个人，
     * 否则 N 个监听者会各开一轮生成、各弹一遍同样的错误（线上表现：错误提示关掉了又回来）。
     */
    private val listeners = CopyOnWriteArrayList<(sessionId: String, body: String) -> Boolean>()

    /** 唤醒动作的独立执行域：不能挂在 AgentTaskRegistry.taskScope 上（那是子 Agent 自己的域）。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 累计「请求过」几次唤醒（含被丢弃的）。与 [triggeredCount] 对比即可看出流失率。 */
    @Volatile
    var requestedCount: Int = 0
        private set

    /** 累计「真正投递给监听者」几次。requestedCount - triggeredCount = 被丢弃/失败的次数。 */
    @Volatile
    var triggeredCount: Int = 0
        private set

    /** 累计「因无监听者而丢弃」几次。>0 说明唤醒发生在 ChatBridge 缺席的窗口里。 */
    @Volatile
    var droppedNoListenerCount: Int = 0
        private set

    /**
     * 注册唤醒监听。由 :app 层（ChatBridge）在构造时绑定——编排层不该反向依赖会话调度层
     *（AGENTS.md §1.3 依赖方向靠注入反转）。
     */
    fun addListener(l: (sessionId: String, body: String) -> Boolean) {
        listeners.add(l)
    }

    fun removeListener(l: (sessionId: String, body: String) -> Boolean) {
        listeners.remove(l)
    }

    /** 当前是否已有监听者（桥是否已就绪）。供调用方判断「此刻唤醒是否有意义」。 */
    fun hasListener(): Boolean = listeners.isNotEmpty()

    /**
     * 请求唤醒。[body] 是给模型看的说明（含结果摘要）。
     *
     * 立刻返回：真正的唤醒是异步的（要抢会话发送权、跑一整轮生成）。
     * 无监听者时不再静默——记 WARN 并计入 [droppedNoListenerCount]，让「通知丢了」可观测。
     */
    fun requestWake(sessionId: String, body: String) {
        val sid = sessionId.takeIf { it.isNotBlank() } ?: return
        requestedCount++
        if (listeners.isEmpty()) {
            // 桥可能只是还没建好（冷启动 / 切换页面）——交给 EarlyWakeHolder 暂存，桥就绪后补发。
            // 只有连 sink 都没人接管（真的没有桥）时才算丢弃，并留一条可观测的 WARN。
            val sink = EarlyWakeHolder.sink
            if (sink != null) {
                runCatching { sink.invoke(sid, body) }
                    .onFailure { com.mcp.LogStore.w("AGENT", "暂存唤醒失败: " + it.message) }
                return
            }
            droppedNoListenerCount++
            com.mcp.LogStore.w("AGENT", "自动唤醒无人接收（无桥）session=$sid dropped=" + droppedNoListenerCount)
            return
        }
        scope.launch {
            runCatching {
                // 只派发给**第一个接受**的监听者，而不是广播给全部。
                //
                // 为什么：一次唤醒 = 开一轮生成。广播给 N 个监听者就是开 N 轮、报 N 次同样的错，
                // 用户看到「刚关掉的提示又回来了」——这不是没清掉，是被重复发了 N 份。
                // 监听者返回 false 表示「我不接」（例如那一刻没有可用实例），继续问下一个。
                var accepted = false
                for (l in listeners) {
                    if (runCatching { l(sid, body) }.getOrDefault(false)) {
                        accepted = true
                        break
                    }
                }
                if (accepted) triggeredCount++
            }.onFailure {
                // 唤醒失败不影响结果交付（已在收件箱里，下一轮仍可见），但必须留痕。
                com.mcp.LogStore.w("AGENT", "自动唤醒失败（已忽略）: " + it.message)
            }
        }
    }
}