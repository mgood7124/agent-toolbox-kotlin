package com.mcp.core.prompt

/**
 * 易变段「只发变化行」的行级增量渲染。
 *
 * 背景：易变段（长期记忆索引、队友进度等）变化时，整段文本被追加到上下文末尾，
 * 旧副本留作历史。整段重发虽然保住了前缀缓存，但每次改动都会重新付整段 token，
 * 频繁变化的长段（记忆索引可达数千字符）累积开销很大。
 *
 * 这里只在同一段的旧文本仍在历史里、且本次变化行数/字数都很小时，渲染「只列增删行」
 * 的短消息；模型用旧副本 + 本轮增量就能得到最新内容。首次出现、变化过大或清空时
 * 返回 null / 由调用方回退全文（安全优先：看不懂的增量不发）。
 */
object VolatileDelta {
    data class Result(val text: String, val added: Int, val removed: Int)

    fun render(
        oldText: String,
        newText: String,
        title: String,
        maxChangedLines: Int = 24,
        maxChars: Int = 1600,
    ): Result? {
        if (oldText.isBlank() || newText.isBlank() || oldText == newText) return null
        val oldLines = oldText.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
        val newLines = newText.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
        val oldSet = oldLines.toHashSet()
        val newSet = newLines.toHashSet()
        val removed = oldLines.filter { it !in newSet }
        val added = newLines.filter { it !in oldSet }
        if (added.isEmpty() && removed.isEmpty()) return null
        if (added.size + removed.size > maxChangedLines) return null
        val text = buildString {
            append(title).append('\n')
            append("（只列本轮变化的行；未列出的旧行继续有效）")
            if (added.isNotEmpty()) {
                append("\n新增/更新：")
                added.forEach { append("\n- ").append(it) }
            }
            if (removed.isNotEmpty()) {
                append("\n删除/被替换的旧行：")
                removed.forEach { append("\n- ").append(it) }
            }
        }
        if (text.length > maxChars) return null
        return Result(text, added.size, removed.size)
    }
}
