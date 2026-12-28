package com.mcp.memory

import com.mcp.core.memory.MemoryItem

/**
 * 记忆库的 Markdown 双向转换：导出 / 导入。

 * 为什么用 Markdown 而不是 JSON 当交换格式：记忆是**给人看的**知识，导出后应该能直接扔进
 * 笔记软件或丢给同事；JSON 只能给程序看。解析侧刻意做得宽容（标题层级、标签行、
 * 分隔符都认），因为它同时服务「本 App 导出的文件」与「用户手写的 md」。
 *
 * 固定格式：
 * ```
 * ## 标题
 * <!-- mind:id=m_xxx tier=fact scope=global tags=a,b -->
 * 正文…
 * ```
 * 元信息用 HTML 注释：Markdown 渲染器不显示，但解析器能精确取回（含 id，便于原样回写）。
 */
object MemoryMarkdown {

    private const val META_PREFIX = "<!-- mind:"

    /** 导出整个库。空库也给一段说明，避免用户拿到 0 字节文件以为导出失败。 */
    fun export(items: List<MemoryItem>, title: String = "mcp 记忆库"): String {
        val sb = StringBuilder()
        sb.append("# ").append(title).append("\n\n")
        if (items.isEmpty()) {
            sb.append("> 空记忆库：还没有任何条目。\n")
            return sb.toString()
        }
        sb.append("> 共 ").append(items.size).append(" 条记忆。本文件可直接编辑后用「记忆」页的导入回灌。\n\n")
        for (item in items.sortedWith(compareByDescending<MemoryItem> { it.pinned }.thenByDescending { it.updatedAt })) {
            sb.append("## ").append(item.title.replace("\n", " ")).append("\n")
            sb.append(META_PREFIX)
            sb.append("id=").append(item.id)
            sb.append(" tier=").append(item.tier)
            sb.append(" scope=").append(item.scope)
            if (item.tags.isNotEmpty()) sb.append(" tags=").append(item.tags.joinToString(","))
            if (item.pinned) sb.append(" pinned=1")
            if (!item.enabled) sb.append(" disabled=1")
            sb.append(" -->\n\n")
            sb.append(item.content.trim()).append("\n\n")
        }
        return sb.toString()
    }

    /**
     * 解析 Markdown 成条目。
     *
     * 两种输入都认：
     *  1. 本 App 导出的格式（带 mind: 元信息注释）；
     *  2. 用户手写的普通 md —— `##` 二级标题切段，每一段一条记忆，标题即条目标题。
     *     没有任何 `##` 的文件整体作为一条（用一级标题或文件名当标题由调用方决定）。
     */
    fun parse(markdown: String, fallbackTitle: String = "导入的记忆"): List<MemoryItem> {
        val text = markdown.replace("\r\n", "\n")
        val out = ArrayList<MemoryItem>()
        var currentTitle: String? = null
        val body = StringBuilder()
        var meta: Map<String, String> = emptyMap()

        fun flush() {
            val t = currentTitle
            val c = body.toString().trim()
            if (t != null && c.isNotEmpty()) {
                out.add(
                    MemoryItem(
                        id = meta["id"] ?: MemoryItem.newId(),
                        title = t,
                        content = c,
                        tags = meta["tags"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                            ?: com.mcp.core.memory.MemoryStore.extractHashtags(c),
                        scope = MemoryItem.normalizeScope(meta["scope"]),
                        tier = MemoryItem.normalizeTier(meta["tier"]),
                        source = MemoryItem.SOURCE_IMPORT,
                        pinned = meta["pinned"] == "1",
                        enabled = meta["disabled"] != "1",
                    ),
                )
            }
            body.setLength(0)
            meta = emptyMap()
        }

        for (line in text.split("\n")) {
            if (line.startsWith("## ")) {
                flush()
                currentTitle = line.removePrefix("## ").trim().ifBlank { null }
            } else if (line.startsWith(META_PREFIX) && currentTitle != null) {
                meta = parseMeta(line)
            } else if (currentTitle == null && line.startsWith("# ")) {
                // 只有一级标题时（用户手写 md 的常见形态）：整篇当一条，标题取它。
                currentTitle = line.removePrefix("# ").trim().ifBlank { fallbackTitle }
            } else {
                if (currentTitle == null) {
                    if (line.isNotBlank()) currentTitle = fallbackTitle
                }
                body.append(line).append('\n')
            }
        }
        flush()
        return out
    }

    private fun parseMeta(line: String): Map<String, String> {
        val inner = line.removePrefix(META_PREFIX).removeSuffix("-->").trim()
        val map = HashMap<String, String>()
        for (part in inner.split(Regex("\\s+"))) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            map[part.substring(0, idx)] = part.substring(idx + 1)
        }
        return map
    }
}