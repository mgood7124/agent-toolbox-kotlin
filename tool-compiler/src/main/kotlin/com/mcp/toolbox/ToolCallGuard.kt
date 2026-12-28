package com.mcp.toolbox

/**
 * 工具调用 id 分级门禁（与调用协议无关的纯逻辑）。
 *
 * 历史上本文件还承担「行式 `tool_call:` / `code <<< >>>` 畸形信封自愈」——
 * 那套逻辑随旧行式协议一起**彻底删除**：中文四行协议没有定界块、没有孤儿闭合符、
 * 元数据也不写在块外，无需整段重写式自愈；解析与校验统一收口在 [parseToolCallCnProtocol]
 * 与 [parseToolArguments]。
 *
 * 保留下来的只有 id 门禁，供 :app 的 CompatChatRunner / AgentOrchestrator 在处理
 * `MessageEvent.ToolCall` 时使用。
 *
 * 分级策略（固定，无外部开关）：
 *  - warning 级（可自愈、不致命）：id 缺失 → 自动补位并附一段给 LLM 的修正提示；
 *  - error 级（致命）：工具 id 重复 → 拒绝放行，返回 Error 文本交由调用方回给 LLM。
 *
 * 文本约定：返回给 LLM 的内容零 emoji，沿用 [ToolRepair] 的聚焦修复风格。
 */
object ToolCallGuard {

    /**
     * 一条调用门禁的结论。
     *
     * @param allow    是否允许放行（error 级问题时为 false）。
     * @param fixedId  id 缺失时补位的唯一 id；无需补位为 null。
     * @param warning  给 LLM 的修正提示（warning 级）；无则为 null。
     * @param error    给 LLM 的错误文本（error 级，拒绝时回传）；无则为 null。
     */
    data class IdVerdict(
        val allow: Boolean,
        val fixedId: String? = null,
        val warning: String? = null,
        val error: String? = null,
    )

    /**
     * 对单个 id 做分级门禁。「轮次」字段对应这里的 id；中文四行协议允许「轮次」
     * 省略或留空，此时由本函数补一个唯一 id。
     *
     * @param rawId  模型给出的「轮次」值（可能为空）。
     * @param seen   本轮已用 id 集合（可变，命中合法 id 会写入），保证批量内唯一。
     */
    fun guardId(rawId: String?, seen: MutableSet<String>): IdVerdict {
        val id = rawId?.trim().takeIf { !it.isNullOrBlank() }
        return when {
            id == null -> {
                val fixed = nextCallId(seen)
                seen.add(fixed)
                IdVerdict(
                    allow = true,
                    fixedId = fixed,
                    warning = "工具调用缺少「轮次」（调用 id），已自动补为 $fixed；" +
                        "下次请在「轮次」标签下一行写一个唯一且非空的 id（例如 call_1）。",
                )
            }
            seen.contains(id) -> IdVerdict(
                allow = false,
                error = "Error: 工具调用被拒绝执行。原因：「轮次」重复（$id）。" +
                    "每个工具调用必须拥有唯一且非空的「轮次」，否则框架无法把工具结果对应回发起的调用。" +
                    "请重新发送，使用互不相同的轮次（例如 call_1、call_2）。",
            )
            else -> {
                seen.add(id)
                IdVerdict(allow = true)
            }
        }
    }

    /** 批量 id 门禁：逐条判定，返回与输入等长的结论列表。 */
    fun guardIds(ids: List<String?>): List<IdVerdict> {
        val seen = LinkedHashSet<String>()
        return ids.map { guardId(it, seen) }
    }

    private fun nextCallId(seen: Set<String>): String {
        var n = 1
        while ("call_$n" in seen) n++
        return "call_$n"
    }
}
