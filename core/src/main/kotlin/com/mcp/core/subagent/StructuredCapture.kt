package com.mcp.core.subagent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 结构化输出的两阶段提交（照抄 deepseek-harness
 * packages/subagent/subagent/src/structured.ts）。
 *
 * 机制：子 Agent 交卷不是靠「最后一条消息」，而是靠**显式调用一个工具**
 * （[TOOL_NAME]）。之所以要两阶段：
 * - **暂存**发生在模型调用工具的那一刻；
 * - **提交**必须等到那次工具执行**权威地成功**之后。
 *
 * 为什么不能一步到位：模型可能调用了这个工具，但工具执行本身失败
 * （被闸门拒绝、嵌套的 run_code 报错）。一步到位会把一份从未真正发生的结果
 * 报给父 Agent——比不交卷更糟，因为它看起来是真的。
 *
 * 按 **执行身份**（[execId]）而不是 call id 认领，是因为同一批步骤里
 * call id 可能重复出现；认错了会把 A 的结果算到 B 头上。
 */
class StructuredCapture(val schema: JsonObject) {

    /** 已被认领的值：执行身份 → 暂存值。 */
    private val staged = LinkedHashMap<String, JsonElement>()

    /** 已提交的值；非 null 即已交卷。 */
    @Volatile
    var captured: JsonObject? = null
        private set

    /** 嵌套在 PTC 程序里、尚未提交的值。 */
    private var pending: JsonElement? = null

    /**
     * 还接不接输入。
     *
     * 暂存到提交之间输入是**关闭**的：让模型在交卷之后继续说话，
     * 只会产生一份与结果矛盾的尾巴。
     */
    fun acceptsInput(): Boolean = staged.isEmpty() && pending == null && captured == null

    /**
     * 暂存一次提交尝试。
     *
     * @return null = 通过；非 null = 一条给模型的**可自愈**错误（本轮即可重试）
     */
    fun stage(execId: String, value: JsonElement): String? {
        if (captured != null) {
            return "结构化结果已记录：这次运行已经完成，后续的「" + TOOL_NAME + "」不再执行。"
        }
        val err = validateAgainstSchema(schema, value)
        if (err != null) return err
        staged[execId] = value
        return null
    }

    /**
     * 提交一次暂存。
     *
     * 只在这次工具执行**权威地成功**之后调用。失败的执行必须走 [discard]，
     * 它留下的暂存值不得被下一次执行捡起来。
     */
    fun commit(execId: String): JsonObject? {
        val value = staged.remove(execId) ?: return null
        val obj = value as? JsonObject
            ?: throw SubagentError(
                "结构化结果必须是 JSON 对象",
                SubagentError.UNSUPPORTED_CAPABILITY,
            )
        captured = obj
        return obj
    }

    /**
     * 丢弃一次失败的暂存。
     *
     * 丢掉之后输入**重新打开**（照抄上游）：一次失败的尝试不该把这次运行锁死。
     */
    fun discard(execId: String) {
        staged.remove(execId)
        pending = null
    }

    /** PTC 嵌套：值挂在外层程序上，等外层成功再提交。 */
    fun stagePending(value: JsonElement) {
        pending = value
    }

    fun commitPending(): JsonObject? {
        val value = pending ?: return null
        pending = null
        val obj = value as? JsonObject ?: return null
        captured = obj
        return obj
    }

    /**
     * 子 Agent 现在能不能交卷。
     *
     * 直属子 Agent 没跑完、或收件箱里还有没处理的输入时**不许交卷**——
     * 否则父 Agent 拿到的是一个「半路上放弃了剩下工作」的结果。
     */
    fun canComplete(ownedChildren: Int, hasPendingInbox: Boolean): Boolean =
        ownedChildren == 0 && !hasPendingInbox

    companion object {
        /** 结构化输出的工具名（照抄上游）。 */
        const val TOOL_NAME = "structured_output"

        /** 追加给子 Agent 的指令（照抄上游语义，中文化）。 */
        const val INSTRUCTION =
            "当你有最终答案时，**必须**用 " + TOOL_NAME + " 工具回报，" +
                "参数要严格符合它的 schema。不要用一段纯文本结束：只有那次工具调用才算你的结果。"

        /** 交卷被拒时给模型的说明。 */
        const val COMPLETE_TOO_EARLY =
            "请先等所有你派出去的子 Agent 跑完、并处理完所有待投递的消息，再提交结构化结果。"

        /** 输入已关闭时的拒绝说明。 */
        const val INPUT_CLOSED =
            "输入已关闭：结构化结果正在结算中，不再接受新的工具调用。"

        /**
         * 最小 JSON Schema 子集校验。
         *
         * 照抄上游的 `assertObjectJsonSchema` 受限子集：只认 object 根、
         * `required`、`properties` 的原始类型与 `enum`。
         *
         * **不实现完整 JSON Schema** 是有意的：本仓的工具参数校验一直用这套受限口径
         * （见 tool-compiler 的 strictifySchema），两处保持一致比各自完备更重要。
         */
        fun validateAgainstSchema(schema: JsonObject, value: JsonElement): String? {
            if (value !is JsonObject) return "结构化结果必须是一个 JSON 对象"
            val props = schema["properties"] as? JsonObject ?: return null
            val required = (schema["required"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.content }
                ?: emptyList()
            for (key in required) {
                if (!value.containsKey(key)) return "结构化结果缺少必填字段 '" + key + "'"
            }
            for ((key, declared) in props) {
                val spec = declared as? JsonObject ?: continue
                val actual = value[key] ?: continue
                val type = (spec["type"] as? JsonPrimitive)?.content ?: continue
                val ok = when (type) {
                    "string" -> actual is JsonPrimitive && actual.isString
                    "number" -> actual is JsonPrimitive && actual.content.toDoubleOrNull() != null
                    "integer" -> actual is JsonPrimitive && actual.content.toLongOrNull() != null
                    "boolean" -> actual is JsonPrimitive && (actual.content == "true" || actual.content == "false")
                    "object" -> actual is JsonObject
                    "array" -> actual is JsonArray
                    else -> true
                }
                if (!ok) return "字段 '" + key + "' 期望类型 " + type + "，实际不是"
                val enum = spec["enum"] as? JsonArray
                if (enum != null && enum.none { (it as? JsonPrimitive)?.content == actual.toString() }) {
                    return "字段 '" + key + "' 不在允许取值范围内"
                }
            }
            return null
        }
    }
}

/**
 * 结算时把「声明了 schema 却没交卷」降级为失败（照抄上游 `captureLocalResult`）。
 *
 * **绝不能报 completed**：一次干净的散文收尾，对一个声明了结构化契约的运行来说
 * 就是失败。而且**不重问**——上游明确选择只跑一次模型请求就报出去，
 * 因为反复索要格式会把它推回散文。
 */
fun downgradeWhenStructuredMissing(
    hasStructuredRequest: Boolean,
    captured: Boolean,
    stopReason: SubagentStopReason,
): SubagentStopReason =
    if (hasStructuredRequest && !captured && stopReason === SubagentStopReason.COMPLETED) {
        SubagentStopReason.ERROR
    } else {
        stopReason
    }
