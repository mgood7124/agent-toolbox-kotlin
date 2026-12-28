package com.mcp.core.subagent

import com.mcp.core.session.SessionHeader

/**
 * 归档准入（照抄 deepseek-harness
 * packages/subagent/subagent/src/archive-admission.ts）。
 *
 * 问题：归档一个会话**连同它的工作**时，它派出去的子 Agent 还活着，
 * 攥着工作目录和并发槽——而它们的父会话已经没了。
 *
 * 六条准入规则（每条对应上游一条测试）：
 * 1. 子会话只有在 header 同时有 parentSession **且** origin == "subagent" 时才算依赖；
 * 2. **fork 被排除**：fork 也带 parentSession，但它是独立对话，不会拖住源会话；
 * 3. 只上报 / 停止 running 的后代；
 * 4. 按持久血缘遍历任意深度，visited 集合让成环或损坏的 header 链能终止；
 * 5. 一个子 Agent 拒绝停止，**不得**连累它的兄弟（见 [stopAll]）；
 * 6. 空闲子 Agent 与 fork 一概不动。
 */
object SubagentArchiveAdmission {

    const val ORIGIN_SUBAGENT = "subagent"

    /** 一个会话是否是「别人的子 Agent」。 */
    fun isSubagentChild(header: SessionHeader): Boolean =
        header.parentSession != null && header.origin == ORIGIN_SUBAGENT

    /** 归档时要一并停掉的、正在跑的子孙。 */
    data class RunningDescendant(
        val childSessionId: String,
        val parentSessionId: String,
        val depth: Int,
    )

    /**
     * 找出该会话**正在跑的**子孙（任意深度、环安全）。
     *
     * @param childIdsOf 读某个会话的目录，返回它的子 Agent 会话 id
     * @param readHeader 读一个子会话的头；读不到则**当作依赖**处理（宁可多停一个，
     *   也不能留下一个攥着工作目录的孤儿——它连「自己在给谁干活」都不知道了）
     */
    fun runningDescendants(
        rootSessionId: String,
        childIdsOf: (String) -> List<String>,
        readHeader: (String) -> SessionHeader?,
        isRunning: (String) -> Boolean,
    ): List<RunningDescendant> {
        val out = ArrayList<RunningDescendant>()
        val visited = HashSet<String>()
        visited.add(rootSessionId)
        val queue = ArrayDeque<Pair<String, Int>>()
        queue.addLast(rootSessionId to 0)
        while (queue.isNotEmpty()) {
            val (parentId, depth) = queue.removeFirst()
            for (childId in childIdsOf(parentId)) {
                if (!visited.add(childId)) continue
                val childHeader = readHeader(childId)
                // 读不到头就当作依赖：宁可多停一个，也不能留下攥着工作目录的孤儿。
                val isChild = childHeader?.let { isSubagentChild(it) } ?: true
                if (!isChild) {
                    // fork 或独立会话：它不依赖本会话，不该被一起拖住。
                    continue
                }
                if (isRunning(childId)) {
                    out.add(RunningDescendant(childId, parentId, depth + 1))
                }
                queue.addLast(childId to depth + 1)
            }
        }
        return out
    }

    /**
     * 逐个停止这些子孙，**一个失败不连累其余**。
     *
     * @param stop 单个停止动作；抛异常只记不续
     * @return 停止失败的会话 id
     */
    fun stopAll(
        descendants: List<RunningDescendant>,
        stop: (RunningDescendant) -> Unit,
        onError: (RunningDescendant, Throwable) -> Unit = { _, _ -> },
    ): List<String> {
        val failed = ArrayList<String>()
        for (d in descendants) {
            try {
                stop(d)
            } catch (e: Throwable) {
                // 上游在这里有一条测试：某个孩子拒绝取消，兄弟**仍要**被停掉。
                // 一次失败就跳出循环 = 整个归档动作留下活着的子 Agent。
                failed.add(d.childSessionId)
                onError(d, e)
            }
        }
        return failed
    }
}
