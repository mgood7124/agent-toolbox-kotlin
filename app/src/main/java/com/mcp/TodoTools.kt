package com.mcp

import android.content.Context
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * LLM 可调用的待办任务工具组。
 *
 * 注册后 LLM 可通过 function calling 完成：
 *  - todo_write      整表替换完整任务清单（对齐 dsh，模型侧主入口）
 *  - list_todos      列出全部任务（Markdown 格式）
 *  - add_todo        添加单个任务
 *  - update_todo     更新任务状态
 *  - import_todos    从 Markdown 批量导入
 *  - delete_todo     删除指定任务
 */

/**
 * 写完主清单后通知前端刷新任务面板（聊天页输入框上方的 todo dock）。
 *
 * 放在工具层而不是 TodoStore：Store 是纯持久化、没有进程级实例表，
 * 让它反过来依赖 ChatBridge 会把「读写文件」和「推送 UI」耦合死。
 * 通知失败不能影响工具结果——面板晚一拍刷新，比让模型以为写入失败要好。
 */
private fun notifyTodoPanel() {
    runCatching { ChatBridge.notifyTodosChanged() }
}

/**
 * 整表替换任务清单（对齐 dsh `todo_write`）。
 *
 * 为什么要有它：多步任务用 add_todo + update_todo 记 5 个步骤要 10 次调用，
 * 每次都把完整清单重新发给模型，token 开销随步数线性涨；整表替换一次就能规划完，
 * 之后每次推进也只花一次调用。dsh 的 todo 工具只有这一种形态。
 *
 * 与用户待办的边界：只替换 [TODO_SOURCE_MODEL] 的条目，用户手动添加的待办原样保留
 * （见 [TodoStore.replaceModelTasks]）。因此返回的 counts 只统计本次提交的清单，
 * 不代表待办页的最终总数。
 *
 * 校验对齐 dsh：content 去空白后不得为空、不得重复；同一时刻最多一条 in_progress
 * （本工程是单线程会话模型，等价于 dsh 的 allowParallelInProgress=false）。
 */
fun todoWrite(context: Context): ToolDef = tool("todo_write") {
    description = """记录或更新任务清单（整表替换）：提交**完整**列表，用于多步骤任务的规划与进度展示。
规则：
- 开始前先规划，每个具体步骤一条；
- 推进时保持至多一条 in_progress（同一时刻只做一件事）；
- 完成一步立即标 completed；
- 每次提交的是完整清单，不是增量；只影响模型自己写的任务，用户手动添加的待办不会被删除。
适用：3 步以上的任务。一步就能完成的小事不用。"""
    array("todos", com.mcp.toolbox.ParamType.OBJECT, minItems = 1) {
        string("content") {
            description = "任务内容，一句简短的祈使句"
        }
        string("status") {
            description = "状态：pending（未开始）| in_progress（正在做）| completed（已完成）"
            enumValues = listOf("pending", "in_progress", "completed")
        }
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val arr = args["todos"]?.jsonArray
                    ?: throw IllegalArgumentException("todos 不能为空")
                if (arr.isEmpty()) throw IllegalArgumentException("todos 不能为空")
                val items = mutableListOf<TodoTask>()
                val seen = mutableSetOf<String>()
                var active = 0
                arr.forEachIndexed { i, el ->
                    val o = el.jsonObject
                    val content = o["content"]?.jsonPrimitive?.content?.trim().orEmpty()
                    if (content.isEmpty()) {
                        throw IllegalArgumentException("todos[$i].content 不能为空")
                    }
                    if (!seen.add(content)) {
                        throw IllegalArgumentException("todos[$i].content 重复：$content")
                    }
                    // 严格三态（dsh 的 schema enum）：非法值必须报错，不能静默落成 pending——
                    // 模型把 completed 拼错时，用户会看到一条永远「待处理」的任务。
                    val rawStatus = (o["status"]?.jsonPrimitive?.content ?: "pending").trim().lowercase()
                    val status = when (rawStatus) {
                        "pending" -> TodoStatus.PENDING
                        "in_progress" -> TodoStatus.IN_PROGRESS
                        "completed" -> TodoStatus.DONE
                        else -> throw IllegalArgumentException(
                            "todos[$i].status 非法：$rawStatus（只允许 pending / in_progress / completed）",
                        )
                    }
                    if (status == TodoStatus.IN_PROGRESS) active++
                    items.add(TodoTask(title = content, status = status, source = TODO_SOURCE_MODEL))
                }
                if (active > 1) {
                    throw IllegalArgumentException("同一时刻只能有一条 in_progress，收到 $active 条")
                }
                // 归属会话：执行期上下文（PTC 子调用 / 模型直调都已绑定），没有就是 null。
                val owner = TodoStore.resolveOwnerSession(com.mcp.ptc.currentSessionId())
                    TodoStore.replaceModelTasks(context, items, ownerSessionId = owner)
                notifyTodoPanel()
                val p = items.count { it.status == TodoStatus.PENDING }
                val a = items.count { it.status == TodoStatus.IN_PROGRESS }
                val d = items.count { it.status == TodoStatus.DONE }
                """{"ok":true,"pending":$p,"inProgress":$a,"completed":$d,"message":"任务清单已更新（整表替换，共 ${items.size} 条）"}"""
            }.getOrElse { e ->
                """{"error":"更新任务清单失败: ${e.message?.take(200)?.replace("\"", "'")}"}"""
            }
        }
    }
}

fun listTodos(context: Context): ToolDef = tool("list_todos") {
    description = "列出所有待办任务（Markdown 格式），按状态分组显示 ID、标题和完成情况。用于了解当前任务列表和进度。"
    handler {
        withContext(Dispatchers.IO) { TodoStore.toMarkdown(context) }
    }
}

fun addTodo(context: Context): ToolDef = tool("add_todo") {
    description = "添加一个新的待办任务，返回新建任务的 ID。"
    string("title") {
        description = "任务标题"
    }
    string("status") {
        description = "初始状态。可选：pending（未完成，默认）、in_progress（进行中）、done（已完成）、failed（失败）、skipped（跳过）"
        required = false
    }
    string("notes") {
        description = "备注说明（可选）"
        required = false
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val title  = args.requireStr("title", "add_todo")
                val status = TodoStatus.fromString(args["status"]?.jsonPrimitive?.content ?: "pending")
                val notes  = args["notes"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
                val task = TodoStore.add(
                        context,
                        title,
                        status,
                        notes,
                        source = TODO_SOURCE_MODEL,
                        ownerSessionId = TodoStore.resolveOwnerSession(com.mcp.ptc.currentSessionId()),
                    )
                notifyTodoPanel()
                """{"ok":true,"id":"${task.id}","title":"${task.title}","status":"${task.status.label}"}"""
            }.getOrElse { e -> """{"error":"添加失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}

fun updateTodo(context: Context): ToolDef = tool("update_todo") {
    description = "更新待办任务的状态。可用任务 ID（#开头）或任务标题关键词定位。"
    string("id_or_title") {
        description = "任务 ID（如 #abc12345）或任务标题关键词（模糊匹配）"
    }
    string("status") {
        description = "新状态：pending（未完成）、in_progress（进行中）、done（已完成）、failed（失败）、skipped（跳过）"
        enumValues = listOf("pending", "in_progress", "done", "failed", "skipped")
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val key    = args.requireStr("id_or_title", "update_todo").trimStart('#')
                val status = TodoStatus.fromString(args.requireStr("status", "update_todo"))
                val task = TodoStore.updateStatus(context, key, status)
                if (task != null) {
                    notifyTodoPanel()
                    """{"ok":true,"id":"${task.id}","title":"${task.title}","status":"${task.status.label}"}"""
                } else {
                    """{"ok":false,"error":"未找到任务：$key"}"""
                }
            }.getOrElse { e -> """{"error":"更新失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}

fun importTodos(context: Context): ToolDef = tool("import_todos") {
    description = """从 Markdown 格式批量导入任务。
复选框格式：
  - [ ]  → 未完成
  - [x]  → 已完成
  - [~]  → 进行中
  - [!]  → 失败
  - [-]  → 跳过
示例：
  - [x] 完成季度汇报 PPT
  - [ ] 阅读第3章
  - [~] 整理桌面文件"""
    string("markdown") {
        description = "包含任务列表的 Markdown 文本"
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val md = args.requireStr("markdown", "import_todos")
                val added = TodoStore.importFromMarkdown(
                        context,
                        md,
                        source = TODO_SOURCE_MODEL,
                        ownerSessionId = TodoStore.resolveOwnerSession(com.mcp.ptc.currentSessionId()),
                    )
                if (added.isNotEmpty()) notifyTodoPanel()
                val titles = added.take(5).joinToString("、") { it.title }
                val more = if (added.size > 5) "…等 ${added.size} 项" else "${added.size} 项"
                """{"ok":true,"added":${added.size},"preview":"$titles ($more)"}"""
            }.getOrElse { e -> """{"error":"导入失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}

fun deleteTodo(context: Context): ToolDef = tool("delete_todo") {
    description = "删除指定的待办任务。支持单个 ID/标题，也支持用逗号、空格或换行分隔的多个 ID/标题，批量删除。"
    string("id_or_title") {
        description = "任务 ID（如 #abc12345）或任务完整标题。多个 ID 用逗号、空格或换行分隔，如 '#abc,#def,#ghi' 或 '#abc #def #ghi'"
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val raw = args.requireStr("id_or_title", "delete_todo")
                val keys = raw.split(Regex("[,、\\s\\n]+")).map { it.trim().trimStart('#') }.filter { it.isNotEmpty() }
                
                if (keys.isEmpty()) {
                    return@runCatching """{"ok":true,"deleted":0,"message":"没有传入任何 ID"}"""
                }
                
                if (keys.size == 1) {
                    val ok = TodoStore.delete(context, keys[0])
                    if (ok) {
                        notifyTodoPanel()
                        """{"ok":true,"deleted":1}"""
                    } else {
                        """{"ok":false,"error":"未找到任务：${keys[0]}"}"""
                    }
                } else {
                    val deleted = TodoStore.deleteAll(context, keys)
                    if (deleted > 0) notifyTodoPanel()
                    """{"ok":true,"deleted":$deleted,"requested":${keys.size}}"""
                }
            }.getOrElse { e -> """{"error":"删除失败: ${e.message?.take(200)?.replace("\"", "'")}"}""" }
        }
    }
}

