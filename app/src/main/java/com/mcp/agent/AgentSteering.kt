package com.mcp.agent
    
    import java.util.concurrent.ConcurrentHashMap
    import java.util.concurrent.ConcurrentLinkedQueue
    
    /**
     * 运行中子 Agent 的**追加指令队列**（对齐 harness 的 send_message → steer）。
     *
     * 为什么不直接中断子 Agent：中断会把这一轮已经产生的工具调用与思考全部作废，
     * 而「纠偏 / 补充要求」绝大多数情况没必要付这个代价。所以只在**轮次边界**取走：
     * 模型下一轮请求发出前看到它，正在跑的这一轮照常跑完。
     *
     * 必须是 [ConcurrentLinkedQueue]：多个父会话可以同时给同一个子 Agent 发消息，
     * 而取走的读侧（轮次边界）与写入侧并发——同 [AgentResultInbox] 里那个 ArrayDeque 闪退的坑。
     */
    object AgentSteering {
    
        private val queues = ConcurrentHashMap<Int, ConcurrentLinkedQueue<String>>()
    
        /** 排入一条追加指令，返回当前待处理条数。 */
        fun send(taskId: Int, text: String): Int {
            val message = text.trim()
            if (message.isEmpty()) return 0
            queues.computeIfAbsent(taskId) { ConcurrentLinkedQueue() }.add(message)
            return queues[taskId]?.size ?: 1
        }
    
        /** 取走并清空该任务的待追加指令；每个轮次边界调一次。 */
        fun drain(taskId: Int): List<String> {
            val queue = queues.remove(taskId) ?: return emptyList()
            // remove 已经摘掉了队列，这里**绝不能抛**：宁可这轮少看到一条，
            // 也不能让整个子 Agent 崩掉。
            return runCatching { queue.toList() }.getOrElse { emptyList() }
        }
    
        /** 待处理条数（观测用）。 */
        fun pending(taskId: Int): Int = queues[taskId]?.size ?: 0
    
        /** 子 Agent 结束/被取消时清掉残留，避免队列无限堆积。 */
        fun clear(taskId: Int) {
            queues.remove(taskId)
        }
    }
    