package com.mcp.agent
    
    import java.util.concurrent.CopyOnWriteArrayList
    
    /**
     * 子 Agent 生命周期事件（对齐 harness `lifecycle.ts:49-51` 的三个事件）。
     *
     * harness 的契约要点：
     * - `subagent/start` 与 `subagent/end` **成对**，中间夹着子 Agent 的整个寿命；
     * - 事件按**委派者** scope 过滤——父 A 只能看见自己派出去的子会话；
     * - 还有 `subagent/provider-removed`，用于后端下线时通知持有者。
     *
     * 为什么要它：此前完成通知只有「结算那一刻」一条通路（[AgentResultInbox] 的 listener），
     * **启动**时刻完全没有钩子。于是 UI 做不到「子 Agent 启动了」这种即时反馈——
     * 只能靠轮询目录去猜有没有新任务；外部也无法订阅任何生命周期变化。
     */
    sealed interface AgentEvent {
        /** 本次委派的主键。所有监听者都用它把 start 与 end 配成一对。 */
        val taskId: Int
    
        /** 发生时刻（epoch millis）。 */
        val at: Long
    
        /** 子会话建立（含创建子会话、fork 锚点、登记目录）。 */
        data class Start(
            override val taskId: Int,
            val parentSessionId: String,
            val label: String,
            val agentName: String,
            val agentDisplayName: String,
            val depth: Int,
            val subSessionId: String?,
            override val at: Long = System.currentTimeMillis(),
        ) : AgentEvent
    
        /** 子会话结算——**所有**结束路径都会发，含成功/失败/超时/取消/跳过。 */
        data class End(
            override val taskId: Int,
            val parentSessionId: String,
            val label: String,
            val agentName: String,
            val stopReason: AgentStopReason,
            val summary: String,
            val subSessionId: String?,
            override val at: Long = System.currentTimeMillis(),
        ) : AgentEvent
    
        /**
         * 后端被移除（对齐 harness 的 `subagent/provider-removed`）。
         *
         * 本项目只有单一后端，暂不主动发；但类型先留着——将来接入多 provider
         * （DeepSeek 逆向 / OpenAI 兼容 / 外部 agent）时，它正是「持有者该知道的坏消息」。
         */
        data class ProviderRemoved(
            val provider: String,
            override val at: Long = System.currentTimeMillis(),
        ) : AgentEvent {
            override val taskId: Int get() = -1
        }
    }
    
    /**
     * 进程级生命周期事件总线。
     *
     * 按父会话分区派发（scope 过滤）：只把属于该父会话的事件投给它的监听者，
     * 父 A 的子 Agent 启动不会吵到父 B 的 UI。
     */
    object AgentLifecycle {
    
        /** 父会话 -> 监听者。弱一致遍历即可，漏一条不该让 UI 卡住。 */
        private val listeners = java.util.concurrent.ConcurrentHashMap<String, CopyOnWriteArrayList<(AgentEvent) -> Unit>>()
    
        /** 全局监听者（不分父会话），用于日志与调试。 */
        private val global = CopyOnWriteArrayList<(AgentEvent) -> Unit>()
    
        /** 订阅某个父会话的事件。返回的 lambda 用于退订。 */
        fun subscribe(parentSessionId: String, listener: (AgentEvent) -> Unit): (AgentEvent) -> Unit {
            listeners.computeIfAbsent(parentSessionId) { CopyOnWriteArrayList() }.add(listener)
            return listener
        }
    
        fun unsubscribe(parentSessionId: String, listener: (AgentEvent) -> Unit) {
            val list = listeners[parentSessionId] ?: return
            list.remove(listener)
            // 空桶及时删掉（与 SubagentEventBus 同）：每个父会话/界面重建都曾永久留一个空表项。
            listeners.computeIfPresent(parentSessionId) { _, current ->
                if (current === list && current.isEmpty()) null else current
            }
        }
    
        fun subscribeAll(listener: (AgentEvent) -> Unit) {
            global.add(listener)
        }

        /**
         * 退订全局监听者。
         *
         * 与 subscribe 成对存在的原因：界面（原生子 Agent 面板）注册后必须能摘掉——
         * 只增不减的全局监听表会在每次重建 Fragment 时多留一份强引用，
         * 顺带把整棵界面对象图拖住不放。
         */
        fun unsubscribeAll(listener: (AgentEvent) -> Unit) {
            global.remove(listener)
        }
    
        /** 广播。**每个监听者都单独 runCatching**——一个崩了不能连累其余（也绝不能影响子 Agent 结算）。 */
        fun emit(event: AgentEvent) {
            val parent = when (event) {
                is AgentEvent.Start -> event.parentSessionId
                is AgentEvent.End -> event.parentSessionId
                is AgentEvent.ProviderRemoved -> ""
            }
            val targets = if (parent.isBlank()) global else {
                global + (listeners[parent] ?: emptyList())
            }
            targets.forEach { listener ->
                runCatching { listener(event) }
                    .onFailure { com.mcp.LogStore.w("AGENT", "生命周期事件处理失败（已忽略）: ${it.message}") }
            }
        }
    }
    