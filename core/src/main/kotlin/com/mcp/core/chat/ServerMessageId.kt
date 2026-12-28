package com.mcp.core.chat

/**
 * 服务端消息 id 的合法性判定（单一事实源）。
 *
 * 为什么要收敛到 core：这个判断此前在两个模块各写一份——
 *  - `app` 的 `MessageIdSpace.isValidServerId`
 *  - `data` 的 `LocalStore.isValidServerMessageId`（其 KDoc 自认是复制，并注明
 *    「未来收敛到 core 时应两处同步删除」）
 *
 * 两份已经**分叉**：`String.toLongOrNull()` 走 `java.lang.Long.parseLong`，
 * 接受前导加号，于是 `"+123"` 在 app 侧判为有效、在 data 侧判为无效。
 * 同一会话锚点在两条路径上得到相反结论，正是 AGENTS.md §1.2 描述的「修一处漏一处」。
 * 漂移后果（按 LocalStore 原注释）：续聊因 parent_message_id 非法被视为新分支，
 * **历史全丢**，且只会在真机复现。
 *
 * 依赖方向合法：`:data -> :core`、`:app -> :core` 均在 AGENTS.md §2.2 的约束内。
 */
fun isValidServerMessageId(id: String?): Boolean {
    if (id.isNullOrEmpty()) return false
    // 只接受纯十进制数字串：显式排除前导 +/-、空白、小数点、科学计数法等
    // Long.parseLong 会接受 "+123"，而服务端 id 永远不带符号，这里必须自行把关，
    // 否则 "+123" 会被判为合法 id。
    if (id.length > 10) return false          // UInt.MAX_VALUE 最多 10 位
    for (ch in id) {
        if (ch < '0' || ch > '9') return false
    }
    val n = id.toLongOrNull() ?: return false
    return n in 1L..UInt.MAX_VALUE.toLong()
}
