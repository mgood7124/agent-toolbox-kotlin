package com.mcp

import android.content.Context
import com.mcp.serialization.McpJson
import java.io.File

/**
 * 待办任务持久化：支持会话隔离
 *
 * 主控使用 sessionId = null → 文件为 ds_todos.json
 * 子 Agent 使用 sessionId = subSessionId → 文件为 ds_todos_{subSessionId}.json
 */
object TodoStore {

    private const val FILE_PREFIX = "ds_todos"
    
    private fun getFileName(sessionId: String? = null): String =
        if (sessionId != null) "${FILE_PREFIX}_${sessionId}.json" else "${FILE_PREFIX}.json"
    
    /** 写入锁，保证多线程并发写入时不会互相覆盖 */
    private val writeLock = Any()
    
    /** 数据版本号：每次增/改/删递增，供 UI 层判断是否需要刷新。 */
    @Volatile
    var version: Long = 0
        private set
    
    private fun bump() { version++ }

    // ───────────────────── CRUD ─────────────────────

    fun load(ctx: Context, sessionId: String? = null): MutableList<TodoTask> {
        val f = File(ctx.filesDir, getFileName(sessionId))
        if (!f.exists()) return mutableListOf()
        return runCatching {
            McpJson.decodeFromString<List<TodoTask>>(f.readText()).toMutableList()
        }.getOrDefault(mutableListOf())
    }

    fun save(ctx: Context, tasks: List<TodoTask>, sessionId: String? = null) {
        synchronized(writeLock) {
            runCatching {
                File(ctx.filesDir, getFileName(sessionId)).writeText(McpJson.encodeToString(tasks))
            }
            bump()
        }
    }

    fun add(
        ctx: Context,
        title: String,
        status: TodoStatus = TodoStatus.PENDING,
        notes: String? = null,
        sessionId: String? = null,
        source: String = TODO_SOURCE_USER,
        ownerSessionId: String? = null,
    ): TodoTask {
        synchronized(writeLock) {
            val tasks = load(ctx, sessionId)
            val task = TodoTask(
                title = title.trim(),
                status = status,
                notes = notes,
                source = source,
                sessionId = ownerSessionId,
            )

            tasks.add(task)
            save(ctx, tasks, sessionId)
            return task
        }
    }

    /**
     * 整表替换「模型写的那部分」任务（对齐 dsh `todo_write` 的整表替换语义）。
     *
     * 只删 [TODO_SOURCE_MODEL] 的旧条目，用户手动添加的待办原样保留：
     * 本工程的清单是用户与模型共用的一份，模型的一次规划不该把用户手写的东西清空。
     * 结果顺序 = 用户条目在前、模型条目按提交顺序在后，便于两边的归属一眼看出来。
     *
     * @return 实际写入的模型条目（带新 id）
     */
    /**
     * 这条任务是否应当被本次整表替换清掉。
     *
     * 只有「模型写的」且「归属就是本会话」才可替换；两个 null 相等**不算**命中 ——
     * 调用方没绑会话、老条目也没归属时，那是两个无关的 null，不能据此删数据。
     */
    fun isReplaceableModelTask(task: TodoTask, ownerSessionId: String?): Boolean {
        if (task.source != TODO_SOURCE_MODEL) return false
        val owner = ownerSessionId ?: return false
        // 无主的老条目（升级前写的）在**有明确归属**的这次替换里一并接管：
        // 否则升级后模型再也清不掉升级前那批任务，用户会看到「越写越多」。
        // 反向保护仍然有效：本次没有归属（owner 为 null）时一条都不动。
        return task.sessionId == null || task.sessionId == owner
    }

    /**
     * 归属会话**只由执行侧决定**，模型参数一律不参与。
     *
     * 归属要是能被模型填，它就有三种把数据弄坏的方式：发明一个不存在的 sessionId
     * （孤儿条目）、抄别的会话的 id（认领别人的任务）、干脆不填（无主，整表替换时
     * 谁都清不掉）。这三种都不会报错，只会悄无声息地把清单弄乱。
     * 所以取值只有一个来源：工具执行期绑定的会话上下文。
     */
    fun resolveOwnerSession(sessionCtx: String?): String? =
        sessionCtx?.trim()?.takeIf { it.isNotEmpty() }

    fun replaceModelTasks(
        ctx: Context,
        items: List<TodoTask>,
        sessionId: String? = null,
        /** 归属会话：只替换这个会话写的模型条目，别的会话的清单原样保留。 */
        ownerSessionId: String? = null,
    ): List<TodoTask> {
        synchronized(writeLock) {
            // 只清「本会话写的模型条目」：用户手写的一律不动；别的会话写的模型条目也不动，
            // 否则会话 A 规划一次，会话 B 的清单就没了。老数据 sessionId 为 null，
            // 按「无归属」处理，升级后第一次整表替换不会把历史条目一次抹掉。
            val kept = load(ctx, sessionId).filter { task ->
                !isReplaceableModelTask(task, ownerSessionId)
            }.toMutableList()
            // 统一盖上本次归属戳，避免模型漏填导致条目「无主」。
            // 归属由执行侧统一盖章（模型给的归属不可信，这里直接覆盖）。
            val stamped = items.map { it.copy(sessionId = ownerSessionId) }
            kept.addAll(stamped)
            save(ctx, kept, sessionId)
            return stamped
        }
    }

    /** 通过 ID 精确匹配，或标题关键词模糊匹配；返回修改后的任务，找不到返回 null。 */
    fun updateStatus(ctx: Context, idOrTitle: String, status: TodoStatus, sessionId: String? = null): TodoTask? {
        synchronized(writeLock) {
            val tasks = load(ctx, sessionId)
            val idx = tasks.indexOfFirst { it.id == idOrTitle }
                .takeIf { it >= 0 }
                ?: tasks.indexOfFirst { it.title.contains(idOrTitle, ignoreCase = true) }
                    .takeIf { it >= 0 }
                ?: return null
            val updated = tasks[idx].copy(status = status, updatedAt = System.currentTimeMillis())
            tasks[idx] = updated
            save(ctx, tasks, sessionId)
            return updated
        }
    }

    fun delete(ctx: Context, idOrTitle: String, sessionId: String? = null): Boolean {
        synchronized(writeLock) {
            val tasks = load(ctx, sessionId)
            val before = tasks.size
            tasks.removeAll { it.id == idOrTitle || it.title.equals(idOrTitle, ignoreCase = true) }
            if (tasks.size < before) { save(ctx, tasks, sessionId); return true }
            return false
        }
    }

    fun deleteAll(ctx: Context, keys: List<String>, sessionId: String? = null): Int {
        if (keys.isEmpty()) return 0
        synchronized(writeLock) {
            val tasks = load(ctx, sessionId)
            val before = tasks.size
            tasks.removeAll { task ->
                keys.any { key -> task.id == key || task.title.equals(key, ignoreCase = true) }
            }
            val deleted = before - tasks.size
            if (deleted > 0) save(ctx, tasks, sessionId)
            return deleted
        }
    }

    // ───────────────────── 批量导入 ─────────────────────

    /**
     * 从 Markdown 复选框语法批量导入任务：
     *   - [ ]  → PENDING
     *   - [x]  → DONE
     *   - [~]  → IN_PROGRESS
     *   - [!]  → FAILED
     *   - [-]  → SKIPPED
     */
    fun importFromMarkdown(
        ctx: Context,
        markdown: String,
        sessionId: String? = null,
        source: String = TODO_SOURCE_USER,
        ownerSessionId: String? = null,
    ): List<TodoTask> {
        val parsed = mutableListOf<TodoTask>()
        val regex = Regex("""^[ \t]*-[ \t]*\[([^\]]*)][ \t]+(.+)$""", RegexOption.MULTILINE)
        regex.findAll(markdown).forEach { m ->
            val box    = m.groupValues[1].trim()
            val title  = m.groupValues[2].trim().trimEnd()
            if (title.isNotEmpty()) {
                val status = TodoStatus.fromString(box)
                parsed.add(
                    TodoTask(title = title, status = status, source = source, sessionId = ownerSessionId),
                )
            }
        }
        if (parsed.isEmpty()) return emptyList()
        val existing = load(ctx, sessionId)
        existing.addAll(parsed)
        save(ctx, existing, sessionId)
        return parsed
    }

    // ───────────────────── Markdown 渲染（供 LLM 读取）─────────────────────

    /**
     * 将所有任务渲染为 LLM 可读的 Markdown 报告。
     * @param excludeDone true 时跳过「已完成」任务（推进模式注入用，避免把已完成任务再推给 LLM）
     */
    fun toMarkdown(
        ctx: Context,
        excludeDone: Boolean = false,
        sessionId: String? = null,
        /**
         * 只渲染这些会话创建的条目（null = 不过滤）。
         *
         * 给推进模式用：清单是全局共用的一份，模型推进自己的任务时不该被子代理或
         * 别的会话的条目干扰；想看全部时不传即可。
         */
        onlyOwnerSessionId: String? = null,
        /** 是否在每条任务后标出归属会话（无归属的不标）。 */
        markSession: Boolean = false,
    ): String {
        val tasks = load(ctx, sessionId)
            .filter { !(excludeDone && it.status == TodoStatus.DONE) }
            // **无归属（sessionId == null）= 全局任务**，任何会话都看得见。
            //
            // 待办页「+」建的条目从来不带会话（TodoStore.add(ctx, title) 没传 sessionId），
            // 于是它 sessionId 为 null；而这里原先只放行「恰好等于本会话」的条目，
            // 结果就是：用户手写的待办在会话里一条都看不见，而 stats() 那边
            // （本来就放行 null）算出来的数字却不为零 —— 同一份数据两套口径。
            // 现在两处统一：null 算全局，照常出现。
            .filter { onlyOwnerSessionId == null || it.sessionId == null || it.sessionId == onlyOwnerSessionId }
        if (tasks.isEmpty()) return "当前没有任何待办任务。"

        val grouped = tasks.groupBy { it.status }

        // 摘要行
        val summary = TodoStatus.values()
            .filter { (grouped[it]?.size ?: 0) > 0 }
            .joinToString(" | ") { "${it.label}: ${grouped[it]!!.size}" }
        val sb = StringBuilder("**待办任务** | $summary")

        // 按状态分组输出
        for (status in TodoStatus.values()) {
            val group = grouped[status] ?: continue
            sb.append("\n\n### ${status.label} (${group.size})")
            group.forEach { t ->
                sb.append("\n- ${status.mdBox} [#${t.id}] ${t.title}")
                t.notes?.let { sb.append(" — $it") }
                if (markSession && t.sessionId != null) sb.append(" @" + shortSession(t.sessionId))
            }
        }
        return sb.toString()
    }

    /**
         * 会话 id 的短名（"oa-3f0c78e2-f4ca-…" → "3f0c78e2"）。
         *
         * 取第一段长度 ≥6 的片段：会话 id 是 "oa-<uuid>" 或 "sub-<uuid>"，
         * uuid 首段才有区分度（拿最后一段会撞车）；前缀 oc 子代理会话时加"子"。
         */
        fun shortSession(sid: String): String {
            val core = sid.split('-', '_').firstOrNull { it.length >= 6 }
                ?: sid.replace("-", "").takeLast(8)
            return if (sid.startsWith("sub")) "子" + core.take(4) else core.take(8)
        }
    
        /** 简单统计：各状态数量。`onlyOwnerSessionId` 非空时只统计该会话（无主的老条目照算）。 */
    fun stats(
        ctx: Context,
        sessionId: String? = null,
        onlyOwnerSessionId: String? = null,
    ): Map<TodoStatus, Int> {
        val grouped = load(ctx, sessionId)
            .filter { onlyOwnerSessionId == null || it.sessionId == null || it.sessionId == onlyOwnerSessionId }
            .groupBy { it.status }
        return TodoStatus.values().associateWith { grouped[it]?.size ?: 0 }
    }
}
