package com.mcp

import com.mcp.core.chat.ChatMessage

/**
 * 「前端同步叶子」要不要重建上下文缓冲的判据（纯逻辑，可 JVM 单测）。
 *
 * ## 背景：三次断点都是它
 *
 * 前端每次重算可见性（`recomputeVisibility`）都会调 `syncActiveBranchToNative()`，把
 * 「最后一条可见消息」的 id 推给原生 `selectBranch`。于是**用户每发一句新提问**，原生
 * 都会收到一个新的叶子 id：
 *
 * ```
 * 上一轮定稿后 activeLeafId = 上一条 final answer（advanceActiveLeaf 设的）
 * 新提问入库 → 前端推来「新 user 消息的 id」
 * → selectBranch 认为「叶子变了」→ seedOpenAIMessages 整段重铺
 * ```
 *
 * 可这条链根本没换分支 —— 只是**沿同一条链往前走了一条**。重铺的代价：
 *  - 历史里没存 tool-call assistant 的 `thinking`，重铺后 `reasoning_content` 全丢
 *    （真机 oa-29dd552b：4374→4375 掉 76,059 token、4420→4421 掉 30,346、4499→4500 掉 60,638）；
 *  - 易变段（记忆索引）被搬到末尾，前缀从它那里断开。
 *
 * ## 判据
 *
 * 新叶子是旧叶子的**后代**（沿 parentId 能走回旧叶子）⇒ 同一条链 ⇒ 不重铺。
 * 旧叶子为空 / 走不回 / 叶子没变 ⇒ 照旧重铺（真换了分支时上下文必须跟着换）。
 */
internal object BranchLeafGuard {

    /**
     * [leafId] 是否在 [ancestorId] 的**下游**（含相等）。
     *
     * 沿 `parentId` 从 [leafId] 往上走，走到 [ancestorId] 即成立；走到根（parentId 空）
     * 或遇到环（步数上限）即不成立。
     */
    fun isDescendant(history: List<ChatMessage>, ancestorId: String, leafId: String): Boolean {
        if (ancestorId.isBlank() || leafId.isBlank()) return false
        if (ancestorId == leafId) return true
        val byId = HashMap<String, ChatMessage>(history.size * 2)
        for (m in history) if (m.id.isNotBlank()) byId[m.id] = m
        var cur = byId[leafId] ?: return false
        var steps = 0
        while (steps <= history.size) {
            val pid = cur.parentId
            if (pid.isBlank()) return false
            if (pid == ancestorId) return true
            cur = byId[pid] ?: return false
            steps++
        }
        return false
    }
}