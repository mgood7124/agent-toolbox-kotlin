package com.mcp.agent

/**
 * 「桥缺席时早到的唤醒」的进程级接收槽（依赖反转：编排层不反向依赖会话调度层）。
 *
 * 为什么需要单独一个 holder：
 * [AgentAutoWake.listeners] 由 ChatBridge 在构造时注册，而**后台任务的完成时刻与桥的生死无关**——
 * 冷启动后主界面还没建、桥已销毁、或用户在别的页面待着，这些窗口里 requestWake 找不到监听者。
 * 早先那种情况下通知直接被丢：任务明明跑完了，模型却永远不会被叫醒。
 *
 * 现在 [AgentAutoWake.requestWake] 发现没有监听者时，改把请求投进这里；
 * ChatBridge 构造完成（listeners 已注册、会话态可用）再把积压的一次性补发。
 * sink 为 null 表示「当前没有任何桥愿意接收」，此时只能丢弃并记 WARN（已在 requestWake 里）。
 */
object EarlyWakeHolder {

    /** 接收早到唤醒：参数同 [AgentAutoWake.requestWake]。由 ChatBridge 的 init 装上。 */
    @Volatile
    var sink: ((sessionId: String, body: String) -> Unit)? = null
}