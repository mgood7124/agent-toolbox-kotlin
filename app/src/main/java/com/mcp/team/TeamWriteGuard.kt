package com.mcp.team

import android.content.Context
import com.mcp.TeamTaskStore
import com.mcp.core.team.TeamTaskStatus

/**
 * 写文件前的**软冲突提醒**（不是锁）。
 *
 * 任务板上已经有 write_scopes：谁声明了改哪块目录。但那条声明目前只是给人看的 ——
 * 真撞车时，是文件已经被覆盖之后才发现（旧内容进 EditHistory，人得自己翻回来）。
 * 这里把提示提前到落笔之前：**只在工具结果里附一句话，绝不阻止写入**。
 *
 * 三个刻意的取舍：
 *  1. **不阻止**：官方语义就是 advisory（"advisory, not a lock"）。这里加锁会引入
 *     「队友死了锁不释放」这类新问题，比撞车更难查。
 *  2. **不加开销**：团队开关关着直接返回空串，普通会话一个字节都不多读。
 *  3. **只报别人**：自己名下任务的范围不提醒（那不是冲突，那是我自己在干活）。
 */
object TeamWriteGuard {

    /**
     * @param path 即将写入的路径（工作区相对或绝对路径都可以，比对时按后缀匹配）。
     * @return 非空 = 要在工具结果里追加的提醒文本；空 = 无需提醒。
     */
    fun conflictNote(ctx: Context, path: String): String {
        // 只有团队会话才检查：普通会话读到这段等于白付一次读盘。
        //
        // ⚠️ 顺序不能反：**执行期上下文优先**，前台会话只做兜底。
        // foregroundSessionId() 取的是「用户正在看的那个会话」——子 Agent 干活时，
        // 它永远是主控会话，于是下面的 `task.ownerId == sid`（排除自己名下）永远不成立：
        // 队友改**自己认领的**那块也会被报「别人正在改」。
        // 这与 ToolRuntime.currentAgentSession 曾经踩的是同一个坑（那次也是顺序反了），
        // 两处口径必须一致。
        val sid = com.mcp.ptc.currentSessionId()?.takeIf { it.isNotBlank() }
            ?: com.mcp.ChatBridge.foregroundSessionId()
        if (sid.isNullOrBlank() || !com.mcp.ChatBridge.isTeamMode(sid)) return ""
        return runCatching { scan(ctx, sid, path) }.getOrDefault("")
    }

    private fun scan(ctx: Context, sid: String, path: String): String {
        val teamId = TeamRoot.of(sid)
        val normalized = path.replace('\\', '/').trimStart('/')
        if (normalized.isBlank()) return ""
        val hits = ArrayList<String>()
        for (view in TeamTaskStore.views(ctx, teamId)) {
            val task = view.task
            // 只看正在做的：待认领的任务还没开始改，已完成的不再动这些文件。
            if (task.status != TeamTaskStatus.IN_PROGRESS) continue
            // 自己名下不算冲突。
            if (task.ownerId == sid) continue
            for (scope in task.writeScopes) {
                val s = scope.replace('\\', '/').trim('/')
                if (s.isBlank()) continue
                // 匹配规则**复用任务板那一份**（TeamTaskBoard.pathWithinScope）：
                // 两边各写一套会给出相反结论 —— 板子提示「重叠」、写守卫说「没冲突」，
                // 用户和模型都无从判断该信哪个。
                if (com.mcp.core.team.TeamTaskBoard.pathWithinScope(normalized, s)) {
                    hits.add((task.ownerName ?: task.ownerId?.take(8) ?: "无主") + " 的 " + task.id + "（声明范围 " + s + "）")
                    break
                }
            }
        }
        if (hits.isEmpty()) return ""
        return "注意：这个路径落在别人正在改的范围里 —— " + hits.joinToString("；") +
            "。写入已照常完成，但对方可能同时在改同一批文件，记得核对最终内容。"
    }
}
