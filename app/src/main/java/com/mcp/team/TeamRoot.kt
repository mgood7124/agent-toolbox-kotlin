package com.mcp.team

import com.mcp.agent.subagent.ChildSessionIndex

/**
 * 从一个会话往上追到**团队根**（照抄 harness 的 `ctx.subagents.rootOf(agent)` 语义）。
 *
 * 团队 = 一棵子 Agent 树，树根是用户那条主会话。任务板挂在**根**上，所有后代共享：
 * 若各用各的会话 id 当团队 id，每个 Agent 都会看到一块只属于自己的空板子，
 * 「共享」就不存在了。
 *
 * 怎么往上追：子会话登录在 [ChildSessionIndex] 里，带着 parentSessionId；
 * 一直追到「没有父」的那一条就是根。追不到（主控会话自己派活、或索引还没落盘）
 * 就把调用者当根 —— 这时它本来就是根。
 *
 * 防成环：索引文件可能被手工改过，父子互相指。用 seen 集合兜底，最多追 [MAX_DEPTH] 层。
 *
 * ## 生命周期：板子随根会话生灭
 *
 * 这里刻意选了「按会话」而不是「按工作目录」：
 *  - 任务板的整个语义是「谁在干活」（认领、负责人、写范围），那些都是**会话级**的事实；
 *    按目录归会变成「项目看板」，得持续人工维护，和这套协作模型不是一回事；
 *  - 官方也是 TeamId = 根 SessionId。
 *
 * 代价是「根会话没了板子就没人认领」，所以两条清理路径必须补齐：
 *  - 删会话时立即清（[com.mcp.ChatBridge.forgetSession] → TeamTaskStore.clearBoardOf）；
 *  - 历史遗留 / 删除中途被杀留下的孤儿，由 [com.mcp.StorageJanitor] 按保留期回收。
 */
object TeamRoot {

    private const val MAX_DEPTH = 16

    /**
     * @param sessionId 任意会话（根 / 子 / 孙）。
     * @return 该会话所属子 Agent 树的根会话 id。
     */
    fun of(sessionId: String): String {
        if (sessionId.isBlank()) return sessionId
        val parents = runCatching {
            ChildSessionIndex.all().associate { it.childId to it.parentSessionId }
        }.getOrElse { return sessionId }

        var current = sessionId
        val seen = HashSet<String>()
        var depth = 0
        while (depth++ < MAX_DEPTH) {
            if (!seen.add(current)) return current
            val parent = parents[current]?.takeIf { it.isNotBlank() } ?: return current
            current = parent
        }
        return current
    }

    /**
     * 从任意会话往上找到「能真正开一轮」的那条会话。
     *
     * 子 Agent 的会话不能自己开一轮（它没有 ChatBridge 的聊天轮语义，只有自己的会话日志），
     * 所以「子会话改的文件该通知谁」的答案是**它的父会话**；父会话若自己也是子 Agent，
     * 就继续往上，直到出现一条真正的主会话 —— 那才是能接话、能派活的入口。
     *
     * 为什么不直接返回 [of] 的根：两者在正常树上相等，但语义不同。
     * 这里的判据是「谁可以开轮」，而根是「谁属于同一个团队」；
     * 混用的后果是有天团队定义一变（比如允许子团队），这里会悄悄跟着错。
     */
    fun wakeTargetOf(sessionId: String): String {
        if (sessionId.isBlank()) return sessionId
        val parents = runCatching {
            ChildSessionIndex.all().associate { it.childId to it.parentSessionId }
        }.getOrElse { return sessionId }
        var current = sessionId
        val seen = HashSet<String>()
        var depth = 0
        while (depth++ < MAX_DEPTH) {
            if (!seen.add(current)) return current
            // 不在索引里 = 不是子会话 = 它能开轮，就是它了。
            val parent = parents[current]?.takeIf { it.isNotBlank() } ?: return current
            current = parent
        }
        return current
    }
}
