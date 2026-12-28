package com.mcp.core.subagent

import com.mcp.core.session.SessionEvent
import com.mcp.core.session.SessionEventTypes
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 子 Agent 的持久身份描述符（照抄 deepseek-harness
 * `packages/subagent/subagent/src/descriptor.ts`）。
 *
 * 这是 `subagent/descriptor` 事件的内容：**子 Agent 自己的重启配置**。
 * 管理器在子 Agent 的第一个 turn 内、第一次请求之前把它追加进去；
 * 冷恢复时折出这一条就能重建 provider / 模型 / 人格 / 工具范围，
 * **不需要第二个配置存储**——于是版本管理、fork 截断、崩溃一致性全都白拿，
 * 因为全世界只有这一份产物。
 *
 * 纯日志事件：不带 `surfaceOp`、永不入模型历史、压缩后仍在。
 *
 * 三处**刻意不落盘**（照抄上游，勿加）：
 * - `subagentDepth`：冷恢复信任会话头里的 `delegationDepth` 作单调下限，
 *   从 0 重数会让恢复出来的子 Agent 以顶层身份去委派；
 * - `outputSchema`：它属于**某一次激活**的结果契约，不是子 Agent 的持久组成；
 * - `maxTokens` 之类的每次激活旋钮：它们预算的是一次运行，不是这段对话。
 *
 * 冷恢复既不还原旧预算、也不继承父级当前预算——用的是恢复后路由自己的默认值。
 */

/** 描述符格式版本。每条 `subagent/descriptor` 都打戳，恢复时逐字要求。 */
const val SUBAGENT_DESCRIPTOR_VERSION = 3

/** 子 Agent 的身份模式。 */
enum class SubagentMode(val wire: String) {
    /** 一次性委派，跑完即止。 */
    ONE_SHOT("one-shot"),

    /** 可续接的对话，支持冷恢复。 */
    CONTINUABLE("continuable"),

    /** **本仓扩展**：知道它存在，但当前运行时接不上（目录来自上一次进程、后端已变）。 */
    UNKNOWN("unknown"),
    ;

    companion object {
        fun ofWire(wire: String?): SubagentMode? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * 子 Agent 的工具范围（上游 `ToolRestriction`）。
 *
 * 原本本仓在这里还加过一个 `ceiling` 字段（权限天花板：只读角色拒掉一切写类工具）。
 * 它已随 AgentType 那一层一起下线——子 Agent 直接跑主 Agent 的全套，不再有
 * 「只读 / 工作区 / 全量」的分级，也就没有第二道闸门要记进恢复依据。
 */
data class SubagentToolFilter(
    val allow: List<String> = emptyList(),
    val deny: List<String> = emptyList(),
)

/** 子 Agent 的持久描述符。 */
sealed interface SubagentDescriptor {
    val version: Int
    val mode: SubagentMode
    val provider: String
    val label: String?

    /** 一次性子 Agent 的描述符。 */
    data class OneShot(
        override val provider: String,
        override val label: String? = null,
    ) : SubagentDescriptor {
        override val version = SUBAGENT_DESCRIPTOR_VERSION
        override val mode = SubagentMode.ONE_SHOT
    }

    /** 可续接子 Agent 的描述符，额外带可恢复的组合。 */
    data class Continuable(
        override val provider: String,
        override val label: String,
        val agentProvider: String? = null,
        val agentModel: String? = null,
        val agentReasoningEffort: String? = null,
        /**
         * 子 Agent 的人格（上游 ChildComposition.persona 槽位）。
         *
         * 本仓已不再写它：子 Agent 没有独立人格，跑的就是主 Agent 的那份身份段
         * （`SystemPromptComposer.identityBlock`）。
         */
        val persona: String? = null,
        /** 恢复时重新施加的工具范围。 */
        val toolFilter: SubagentToolFilter? = null,
        /**
         * 只读 plan 模式（用户要求评审者只读；恢复时必须原样恢复，否则一个只读 Critic
         * 被冷恢复成可写 Agent，会绕过评审只读硬校验）。旧描述符没有该字段 → 默认 false。
         */
        val planOnly: Boolean = false,
    ) : SubagentDescriptor {
        override val version = SUBAGENT_DESCRIPTOR_VERSION
        override val mode = SubagentMode.CONTINUABLE
    }
}

/** 描述符字段名；严格校验用（照抄上游的四张键表）。 */
private object DescriptorKeys {
    val BASE = setOf("version", "mode", "provider", "label")
    val CONTINUABLE = BASE + setOf(
        "agentProvider", "agentModel", "agentReasoningEffort", "persona", "toolFilter", "planOnly",
    )
    val TOOL_FILTER = setOf("allow", "deny")
}

/**
 * 拒绝声明 schema 之外的字段。
 *
 * 为什么要这么严：描述符是**恢复的唯一依据**。一个多出来的、读方不认识的字段，
 * 可能是写方以为生效了的某个旋钮——静默忽略等于恢复出一个配错了的子 Agent，
 * 而它看上去完全正常。
 */
private fun assertKnownKeys(value: JsonObject, keys: Set<String>, path: String) {
    val unknown = value.keys.firstOrNull { it !in keys }
    if (unknown != null) {
        throw SubagentError(
            "落盘的 subagent 描述符 " + path + " 含有未知字段 '" + unknown + "'。" +
                "无法确定写方是否依赖它，故拒绝解释整条记录。",
            SubagentError.NOT_RESUMABLE,
        )
    }
}

private fun optString(value: JsonObject, key: String, path: String): String? {
    if (!value.containsKey(key)) return null
    val el = value[key] as? JsonPrimitive
    if (el == null || !el.isString) {
        throw SubagentError(
            "落盘的 subagent 描述符 " + path + " 的字段 '" + key + "' 不是字符串",
            SubagentError.NOT_RESUMABLE,
        )
    }
    return el.content
}

private fun reqString(value: JsonObject, key: String, path: String): String {
    return optString(value, key, path)
        ?: throw SubagentError(
            "落盘的 subagent 描述符 " + path + " 缺少必填字段 '" + key + "'",
            SubagentError.NOT_RESUMABLE,
        )
}

private fun optBool(value: JsonObject, key: String, path: String): Boolean? {
    if (!value.containsKey(key)) return null
    val el = value[key] as? JsonPrimitive
    val bool = el?.booleanOrNull
    if (el == null || el.isString || bool == null) {
        throw SubagentError(
            "落盘的 subagent 描述符 " + path + " 的字段 '" + key + "' 不是布尔值",
            SubagentError.NOT_RESUMABLE,
        )
    }
    return bool
}

private fun stringList(value: JsonObject, key: String, path: String): List<String>? {
    if (!value.containsKey(key)) return null
    val arr = value[key] as? JsonArray
        ?: throw SubagentError(
            "落盘的 subagent 描述符 " + path + " 的字段 '" + key + "' 不是数组",
            SubagentError.NOT_RESUMABLE,
        )
    return arr.map { (it as? JsonPrimitive)?.content ?: "" }
}

private fun parseToolFilter(value: JsonObject, path: String): SubagentToolFilter {
    assertKnownKeys(value, DescriptorKeys.TOOL_FILTER, path)
    return SubagentToolFilter(
        allow = stringList(value, "allow", path) ?: emptyList(),
        deny = stringList(value, "deny", path) ?: emptyList(),
    )
}

/**
 * 解析一条落盘的描述符。
 *
 * @return 版本不认识时返回 **null**（而不是抛错）：这只说明「这个运行时解释不了它」，
 *   读方据此把该子 Agent 判为不可恢复即可，不该让**整篇日志**都读不出来。
 *   字段非法则抛错——那是损坏，必须响亮。
 */
fun parseSubagentDescriptor(data: JsonObject): SubagentDescriptor? {
    val version = (data["version"] as? JsonPrimitive)?.content?.toIntOrNull() ?: return null
    if (version != SUBAGENT_DESCRIPTOR_VERSION) return null
    val mode = SubagentMode.ofWire((data["mode"] as? JsonPrimitive)?.content)
        ?: throw SubagentError(
            "落盘的 subagent 描述符有未知的 mode: " + data["mode"],
            SubagentError.NOT_RESUMABLE,
        )
    val path = "v" + version + "/" + mode.wire
    return when (mode) {
        SubagentMode.ONE_SHOT -> {
            assertKnownKeys(data, DescriptorKeys.BASE, path)
            SubagentDescriptor.OneShot(
                provider = reqString(data, "provider", path),
                label = optString(data, "label", path),
            )
        }
        SubagentMode.CONTINUABLE -> {
            assertKnownKeys(data, DescriptorKeys.CONTINUABLE, path)
            SubagentDescriptor.Continuable(
                provider = reqString(data, "provider", path),
                label = reqString(data, "label", path),
                agentProvider = optString(data, "agentProvider", path),
                agentModel = optString(data, "agentModel", path),
                agentReasoningEffort = optString(data, "agentReasoningEffort", path),
                persona = optString(data, "persona", path),
                toolFilter = (data["toolFilter"] as? JsonObject)
                    ?.let { parseToolFilter(it, path + "/toolFilter") },
                planOnly = optBool(data, "planOnly", path) ?: false,
            )
        }
        SubagentMode.UNKNOWN -> throw SubagentError(
            "落盘的 subagent 描述符不能声明 mode=unknown——那是目录层的降级标记，不是子 Agent 的自我声明",
            SubagentError.NOT_RESUMABLE,
        )
    }
}

/**
 * 把描述符编回落盘形状。
 *
 * 必须**无损**：这份载荷是恢复的唯一依据，编丢了字段就等于恢复出一个配错的子 Agent。
 * 只写声明过的字段——把一堆 null 落盘等于让读方以为这些旋钮被显式设成了空。
 */
fun snapshotSubagentDescriptor(d: SubagentDescriptor): JsonObject = buildJsonObject {
    put("version", d.version)
    put("mode", d.mode.wire)
    put("provider", d.provider)
    if (d.label != null) put("label", d.label)
    if (d is SubagentDescriptor.Continuable) {
        d.agentProvider?.let { put("agentProvider", it) }
        d.agentModel?.let { put("agentModel", it) }
        d.agentReasoningEffort?.let { put("agentReasoningEffort", it) }
        d.persona?.let { put("persona", it) }
        if (d.planOnly) put("planOnly", true)
        d.toolFilter?.let { filter ->
            put("toolFilter", buildJsonObject {
                if (filter.allow.isNotEmpty()) {
                    put("allow", JsonArray(filter.allow.map { JsonPrimitive(it) }))
                }
                if (filter.deny.isNotEmpty()) {
                    put("deny", JsonArray(filter.deny.map { JsonPrimitive(it) }))
                }
            })
        }
    }
}

/** 组装一条 `subagent/descriptor` 事件。**必须落在第一次请求之前。** */
fun descriptorEvent(seq: Long, time: Long, d: SubagentDescriptor): SessionEvent = SessionEvent(
    type = SessionEventTypes.SUBAGENT_DESCRIPTOR,
    seq = seq,
    time = time,
    data = snapshotSubagentDescriptor(d),
    surfaceOp = null,
)

/**
 * 从一条事件流里折出描述符（照抄上游 `foldSubagentDescriptor`）。
 *
 * **第一条为准**：写方只该追加一次；出现第二条说明有 bug 或损坏，
 * 而继续读下去会拿一个来历不明的组合去恢复子 Agent。认第一条、忽略其余是
 * 与上游一致的取舍。
 */
fun foldSubagentDescriptor(events: List<SessionEvent>): SubagentDescriptor? =
    events.firstOrNull { it.type == SessionEventTypes.SUBAGENT_DESCRIPTOR }
        ?.let { parseSubagentDescriptor(it.data) }
