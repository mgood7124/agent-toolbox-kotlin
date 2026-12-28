package com.mcp.agent
    
    import kotlinx.coroutines.CoroutineScope
    import kotlinx.coroutines.Dispatchers
    import kotlinx.coroutines.Job
    import kotlinx.coroutines.SupervisorJob
    import kotlinx.coroutines.delay
    import kotlinx.coroutines.launch
    import java.util.concurrent.ConcurrentHashMap
    import java.util.concurrent.atomic.AtomicInteger
    
    /**
     * 进程级子 Agent 任务台账：task_id 分配 + 任务表 + 后台 Job + 执行域。
     *
     * **为什么从 [AgentOrchestrator] 里抽出来**（别改回去）：
     * 编排器实例是**运行时级**的——[com.mcp.composition.ToolRuntime.get] 命中 destroyed 会重建；
     * 而后台委派任务的寿命比运行时长。此前这条链路是
     *
     *     SessionFragment.onDestroy
     *       → ChatBridge.destroy() → ToolRuntime.destroy() → AgentOrchestrator.destroy() → scope.cancel()
     *
     * 于是一条正在跑的后台子 Agent 会被**静默杀掉**：协程被取消、状态永远停在 RUNNING，
     * 而新运行时拿到的是一张空任务表，模型手里的 task_id 从此查不到任何东西。
     * 真机表现：`delegate_to_agent(run_in_background=true)` 返回 `task_id=1`，
     * 紧接着 `agent_status(task_id=1)` 报「任务 #1 不存在或已过期」——后台委派等于不可用。
     *
     * 已有先例：[com.mcp.SessionStateStore.toolExecScope] 同样是进程级、不随会话桥销毁，
     * 理由写在 ChatBridge.destroy 的注释里（工具等待协程要活过聊天页）。后台子 Agent 同理：
     * 它是后台工作，不属于任何一个聊天页。
     *
     * 生命周期：本对象不做主动 cancel。每个子 Agent 都被
     * [AgentOrchestrator.timeoutMs] 的 withTimeout 兜住，最长 timeoutMs 后自然结束；
     * 真正需要提前停止时唯一入口是 `agent_cancel`。
     */
    object AgentTaskRegistry {
    
        /** 后台任务与延迟清理共用的执行域，进程级。 */
        val taskScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    
        private val taskIdCounter = AtomicInteger(0)
    
        /** 活跃/已完成（保留窗口内）任务表。弱一致遍历即可，单条读写用 get/put。 */
        private val tasks = ConcurrentHashMap<Int, AgentTask>()
    
        /** 异步委派任务的 Job，用于 `agent_cancel` 真正取消协程。 */
        private val jobs = ConcurrentHashMap<Int, Job>()
    
        /** 分配一个任务 ID。 */
        fun nextId(): Int = taskIdCounter.incrementAndGet()
    
        /** 登记任务。同 id 覆盖（不会发生，id 单调递增）。 */
        fun register(task: AgentTask) {
            tasks[task.id] = task
        }
    
        /** 绑定后台 Job。 */
        fun attachJob(id: Int, job: Job) {
            jobs[id] = job
        }
    
        /** 解绑 Job 并返回（取消时用）。 */
        fun detachJob(id: Int): Job? = jobs.remove(id)
    
        /** 查询单个任务。 */
        fun get(id: Int): AgentTask? = tasks[id]
    
        /** 列出全部在册任务（agent_status 不传 id 时用）。 */
        fun list(): List<AgentTask> = tasks.values.toList()

    /**
     * 某父会话下的全部子 Agent 任务，按创建顺序。
     *
     * 给会话列表的树形展示用：此前子 Agent 的内容与进度**在 UI 上完全不可见**——
     * 只能靠模型主动 `agent_status` 查，而那个结果只有模型看得到，用户看不到。
     *
     * 弱一致遍历即可（tasks 是 ConcurrentHashMap、单条字段都 @Volatile）：树形展示允许
     * 「刚好漏掉一条刚启动的」，不该为强一致去加锁拖慢列表刷新。
     */
    fun listByParent(parentSessionId: String): List<AgentTask> =
        if (parentSessionId.isBlank()) emptyList()
        else tasks.values.filter { it.parentSessionId == parentSessionId }.sortedBy { it.createdAt }
    
        /** 立即移除（取消后由调用方决定何时清）。 */
        fun remove(id: Int) {
            tasks.remove(id)
            jobs.remove(id)
        }
    
        /**
         * 终态任务延迟清理：让模型在任务结束后的一小段时间内仍能查到结果与耗时，
         * 而不是立刻变成「不存在或已过期」。
         */
        fun scheduleRemoval(id: Int, delayMs: Long = RETAIN_AFTER_FINISH_MS) {
            taskScope.launch {
                delay(delayMs)
                tasks.remove(id)
                jobs.remove(id)
            }
        }
    
        /** 终态保留时长：与旧的实现保持一致，不改变既有行为窗口。 */
        const val RETAIN_AFTER_FINISH_MS = 60_000L
    }
    