package com.mcp.agent.subagent

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 子会话事件总线：子 Agent 写出一条事件就通知它的观察者。
 *
 * ## 为什么需要它
 *
 * 子 Agent 的产出落在 @BT@files/subagent/<id>.jsonl@BT@，而页面要在它生成时实时上屏。
 * 此前只有两条路：
 * - 轮询读文件（400ms 一次全量解析）→ 延迟 + O(n²)，且延迟是白付的；
 * - 让主 Agent 那样订阅 —— 但没有可订阅的信号。
 *
 * 写事件的**唯一入口**是 [OrchestratorAgentFactory.appendEvent]，在那里挂一次通知即可
 * （§1.2：同一事实只有一处）。
 *
 * ## 为什么不给主 Agent 也挂一个
 *
 * 主 Agent 的流本来就是推的：LLM 的 SSE 回调直接 emitStream。子 Agent 这条路
 * 是「先落盘、再把盘上的新内容推给页面」，缺的是「落盘时打声招呼」—— 补上这一声，
 * 两侧就同构了。
 */
object SubagentEventBus {

    private val listeners = ConcurrentHashMap<String, CopyOnWriteArrayList<() -> Unit>>()

    /** 订阅某子会话的新事件；返回取消函数（调用方持有，取消时务必调用）。 */
    fun subscribe(childId: String, onAppend: () -> Unit): () -> Unit {
        val list = listeners.computeIfAbsent(childId) { CopyOnWriteArrayList() }
        list.add(onAppend)
        return {
            list.remove(onAppend)
            // 监听者全退掉后把空桶删掉：曾经每个子会话都永久留一个空 CopyOnWriteArrayList，
            // 长期运行/大量子 Agent 时 map 只增不减。
            listeners.computeIfPresent(childId) { _, current ->
                if (current === list && current.isEmpty()) null else current
            }
        }
    }

    /**
     * 有一条新事件落到盘上了。
     *
     * 逐个隔离：一个监听者抛异常不能带倒其余，更不能影响子 Agent 自身结算。
     *
     * @param count 该子会话当前的事件总数（观察者据此只取增量，不必全量重扫）。
     */
    fun notify(childId: String, count: Int) {
        val list = listeners[childId] ?: return
        for (cb in list) {
            runCatching { cb() }
                .onFailure { com.mcp.LogStore.w("AGENT", "子会话事件监听者抛异常（已忽略）: " + it.message) }
        }
    }

    /** 该子会话当前是否有人在听。 */
    fun hasListeners(childId: String): Boolean = listeners[childId]?.isNotEmpty() == true
}