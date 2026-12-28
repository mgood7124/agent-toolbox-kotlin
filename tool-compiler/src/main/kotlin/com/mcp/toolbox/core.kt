@file:JvmName("ToolboxCore")
package com.mcp.toolbox

import com.mcp.serialization.McpJson
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

/**
 * 参数 JSON 类型，映射到 JSON Schema 的 `type` 字段。
 */
enum class ParamType(val jsonName: String) {
    STRING("string"),
    INTEGER("integer"),
    NUMBER("number"),
    BOOLEAN("boolean"),
    ARRAY("array"),
    OBJECT("object"),
    /** 任意 JSON 值（string/number/object/array/bool/null 均可），对应空 schema `{}`。 */
    JSON("json")
}

/**
 * 单个工具参数的定义（编译产物的一部分，最终序列化为 JSON Schema 的 `properties` 条目）。
 *
 * @param name       参数名（LLM 调用时作为 key）
 * @param type       参数类型
 * @param description 给 LLM 看的自然语言说明
 * @param required   是否必填
 * @param enumValues 枚举约束（仅基础类型有效）
 * @param default    默认值（JSON 原语），LLM 未传时使用
 * @param items      ARRAY 的元素类型
 * @param itemEnum   ARRAY 元素枚举约束（可选）
 * @param properties OBJECT 的嵌套属性
 */
data class ParamSpec(
    val name: String,
    val type: ParamType,
    val description: String = "",
    val required: Boolean = true,
    val enumValues: List<String> = emptyList(),
    val default: JsonElement? = null,
    val items: ParamType? = null,
    val itemEnum: List<String> = emptyList(),
    val properties: Map<String, ParamSpec> = emptyMap(),
    val elementProperties: Map<String, ParamSpec> = emptyMap(),
    // ── 数量 / 长度约束（JSON Schema 标准关键字，模型调用前即可见）──
    /** ARRAY 元素数下限。 */
    val minItems: Int? = null,
    /** ARRAY 元素数上限。如 ask_user 的 questions 限 1-4。 */
    val maxItems: Int? = null,
    /** STRING 最短字符数。 */
    val minLength: Int? = null,
    /** STRING 最长字符数。 */
    val maxLength: Int? = null,
    /**
     * 是否为「多行值」参数（如 write_file 的 content、edit_file 的 old_string/new_string、run_bash 的 script）。
     * 中文四行协议下多行内容写进「数据」标签的 JSON 字符串；旧行式才必须用 `参数名 <<< … >>>` 定界块包裹，否则内容会被截断或解析歧义。
     * 该标志只用于工具清单的值格式提示，不写入 JSON Schema（避免破坏契约字节 / strict 模式）。
     */
    val multiLine: Boolean = false
) {
    /** 渲染成 JSON Schema 片段（JsonObject）。 */
    fun toJsonSchema(): JsonObject = buildJsonObject {
        // JSON 类型不输出 type（等价于空 schema `{}`），让模型可传任意 JSON 值，
        // 避免把整段参数写成字符串后内部 JSON 还得转义、进而破坏外层 JSON 解析。
        if (type != ParamType.JSON) put("type", type.jsonName)
        if (description.isNotEmpty()) put("description", description)
        if (enumValues.isNotEmpty()) putJsonArray("enum") { enumValues.forEach { add(it) } }
        // 数量/长度约束：写进 schema 让模型**调用前**就看到，比事后报错更有效；
        // JsonSchemaSubset 同一组关键字会在 dispatch 入口复核（双重保险）。
        minItems?.let { put("minItems", it) }
        maxItems?.let { put("maxItems", it) }
        minLength?.let { put("minLength", it) }
        maxLength?.let { put("maxLength", it) }
        if (default != null) put("default", default)
        when (type) {
            ParamType.ARRAY -> putJsonObject("items") {
                put("type", (items ?: ParamType.STRING).jsonName)
                if (itemEnum.isNotEmpty()) putJsonArray("enum") { itemEnum.forEach { add(it) } }
                // element=OBJECT 时，把元素对象的嵌套属性展开为 items.properties，
                // 引导模型按结构填充数组元素（如 questions 数组的每项 {question,type,options,multi_select}）。
                if (items == ParamType.OBJECT && elementProperties.isNotEmpty()) {
                    putJsonObject("properties") {
                        elementProperties.entries.sortedBy { it.key }.forEach { (k, v) -> put(k, v.toJsonSchema()) }
                    }
                    val req = elementProperties.filterValues { it.required }.keys.sorted()
                    if (req.isNotEmpty()) putJsonArray("required") { req.forEach { add(it) } }
                }
            }
            ParamType.OBJECT -> {
                putJsonObject("properties") {
                    properties.entries.sortedBy { it.key }.forEach { (k, v) -> put(k, v.toJsonSchema()) }
                }
                val req = properties.filterValues { it.required }.keys.sorted()
                if (req.isNotEmpty()) putJsonArray("required") { req.forEach { add(it) } }
            }
            // JSON：任意值，无 type 约束，这里不追加任何字段。
            ParamType.JSON -> Unit
            else -> Unit
        }
    }
}

/**
 * 一个「编译后」的工具：含元数据、输入 JSON Schema，以及处理函数。
 *
 * 处理函数接收 LLM 下发的 arguments（[JsonObject]），返回给 LLM 的结果文本。
 */
data class ToolDef(
    val name: String,
    val description: String,
    val parameters: Map<String, ParamSpec> = emptyMap(),
    val handler: suspend (JsonObject) -> String
) {
    /** 必填参数名列表（惰性：dispatch 校验热路径每次都会用到）。 */
    val requiredParams: List<String> by lazy { parameters.filterValues { it.required }.keys.toList() }

    /**
     * 完整输入 JSON Schema（properties + required）。
     * 惰性构造并复用同一实例：schema 校验是每次 dispatch 的热路径，不能每次重建。
     */
    val inputSchema: JsonObject by lazy {
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                parameters.entries.sortedBy { it.key }.forEach { (k, v) -> put(k, v.toJsonSchema()) }
            }
            if (requiredParams.isNotEmpty()) {
                putJsonArray("required") { requiredParams.sorted().forEach { add(it) } }
            }
        }
    }
}

/**
 * 解析 LLM 参数用的宽松 JSON。
 * 统一指向 [McpJson]（ignoreUnknownKeys + coerceInputValues + isLenient），
 * 与 :app 端迁移目标一致，避免两套 Json 配置行为分叉。
 */
val LenientJson: Json = McpJson

/** 打印/序列化给 LLM 的 JSON 定义时用的美化实例。 */
val PrettyJson: Json = Json { prettyPrint = true; isLenient = true }

/**
 * 契约条目：provider 可见的工具快照（注册时规范化一次并缓存，保证字节稳定——
 * DeepSeek 前缀缓存命中的前提，对齐官方 contract.go）。
 */
data class ContractEntry(
    val name: String,
    val description: String,
    val readOnly: Boolean,
    val schema: JsonObject
)

/**
 * handler 抛异常时的面向模型文案。
 *
 * 为什么不直接回灌 `e.message`：
 *  - `e.message` 为 null 时，旧写法退化成 `e::class.simpleName`，模型只看到
 *    字面量 NullPointerException，既不知道发生了什么也无法自愈。
 *    FileTools.MissingArgException 的 KDoc 记录过这个坑（那时只修了 requireStr 入口，
 *    出口原样留着），这里一并修掉。
 *
 * 公开而非 internal：`:app` 的 ChatBridge 工具分发 catch 也调它（那里同样需要区分
 * 「参数问题」与「环境问题」），按 AGENTS.md §1.2 宁可公开也不复制两份。
 *  - 不同异常类型给模型的**下一步动作**不同：参数问题让他重发调用，环境问题让他换方案。
 *    一律套用同一条「重发调用」会把它引向错误方向。
 */
fun handlerFailureMessage(toolName: String, e: Throwable): String {
    val raw = e.message?.takeIf { it.isNotBlank() }
    return when {
        raw == null ->
            "工具 '" + toolName + "' 执行失败，但未提供失败原因（异常类型 " + e::class.simpleName + "）。" +
                "请改用更简单的参数重试一次；若仍失败，请告知用户该工具在此环境下不可用。"
        e is IllegalArgumentException ->
            "工具 '" + toolName + "' 的参数不合法：" + raw + "。请按上面的字段要求修正参数后重试。"
        e is java.io.FileNotFoundException ->
            "工具 '" + toolName + "' 找不到目标文件：" + raw + "。请先用 list_files / glob 确认路径是否存在。"
        e is java.io.IOException ->
            "工具 '" + toolName + "' 发生 IO 错误：" + raw + "。请检查目标路径的读写权限，或换一个路径重试。"
        e is SecurityException ->
            "工具 '" + toolName + "' 被系统权限拦截：" + raw + "。请改用已授权的目录（如 SAF 授权目录）或应用内部路径。"
        e is kotlinx.coroutines.TimeoutCancellationException ->
            "工具 '" + toolName + "' 执行超时。请缩小单次工作量（如分批读取、更小的范围）后重试。"
        else ->
            "工具 '" + toolName + "' 执行失败：" + raw + "。请检查输入是否合理；若多次重试仍失败，请告知用户具体失败现象。"
    }
}

/** 递归排序 JsonObject 的键（properties/items 内部也排序），保证 schema 字节稳定。 */
internal fun canonicalizeSchema(el: JsonElement): JsonElement = when (el) {
    is JsonObject -> JsonObject(el.entries.sortedBy { it.key }.associate { (k, v) -> k to canonicalizeSchema(v) })
    is JsonArray -> JsonArray(el.map { canonicalizeSchema(it) })
    else -> el
}

/**
 * 工具注册表：收集所有工具，提供「分发执行」能力。
 *
 * 用法：
 * ```kotlin
 * val box = Toolbox().apply { registerAll(calculator(), currentTime()) }
 * val out = ToolCompiler.toOpenAi(box.all())   // 喂给 LLM 的 tools 定义
 * runBlocking { val r = box.dispatch("calculator", """{"expression":"1+2"}""") }
 * ```
 */
/**
 * 工具调用钩子的判定结果。
 *
 * 插件钩子脚本必须输出这三者之一的 JSON：
 *   {"action":"allow"}                      → 放行（结果不变）
 *   {"action":"deny","reason":"..."}       → 阻断，reason 作为工具结果回给模型
 *   {"action":"rewrite","arguments":{...}}  → 改写参数后继续分发
 * 解析失败 / 超时 / 脚本报错一律按 [Allow] 处理：钩子坏了不能把工具链拖死。
 */
sealed interface ToolHookDecision {
    /** 放行，可选地改写参数（rewriteArguments 为 null 表示原样）。 */
    data class Allow(val rewriteArguments: JsonObject? = null) : ToolHookDecision
    /** 阻断本次调用，[reason] 原样作为工具结果返回给模型。 */
    data class Deny(val reason: String) : ToolHookDecision
}

/**
 * 一次工具调用的钩子：在工具真正执行**之前**介入。
 *
 * 设计约束（对齐插件机制的整体安全模型）：
 *  - 钩子只能看见/影响**一次调用**，拿不到会话历史；
 *  - 不提供 post 钩子：结果改写意味着插件能伪造任何工具的输出，风险远大于收益；
 *  - 宿主对钩子有超时兜底，超时按放行处理，并记一条日志。
 */
fun interface ToolCallHook {
    /**
     * @param toolName 被调用的工具名（已规范化）
     * @param arguments 已通过 schema 校验的参数
     * @return 放行（可改写参数）或阻断
     */
    suspend fun beforeCall(toolName: String, arguments: JsonObject): ToolHookDecision
}

/**
 * 只能拒绝的执行守卫。返回非空字符串即拒绝，null 表示不拦截。
 *
 * 安全判定不能放可重排的 waterfall——guard 没有 allow，
 * 顺序就不能把一次拒绝翻回许可。
 */
fun interface ToolExecutionGuard {
    fun check(toolName: String, arguments: JsonObject): String?
}

/** 只包住工具本体执行的环绕钩子；参数已经定型，结果改写属于 post-execute。 */
fun interface ToolExecuteHook {
    suspend fun aroundExecute(toolName: String, arguments: JsonObject, next: suspend () -> String): String
}

/** 改写最终结果；实现抛错时按原文返回，不能影响主链。 */
fun interface ToolPostExecuteHook {
    fun afterExecute(toolName: String, arguments: JsonObject, result: String): String
}

/** 只读结果观测；失败只记日志，不影响主链。 */
fun interface ToolResultHook {
    fun onResult(toolName: String, arguments: JsonObject, result: String)
}

/** 保留的工具传输名。run_code 不能被 pre-execute deny，否则 PTC 会自锁。 */
object ReservedToolNames {
    const val RUN_CODE = "run_code"
}

/** 钩子链跑完后的结论（内部用，不暴露给插件）。 */
internal sealed interface HookOutcome {
    /** 全部放行，带最终参数。 */
    data class Pass(val arguments: JsonObject) : HookOutcome
    /** 被某个钩子阻断。 */
    data class Denied(val reason: String) : HookOutcome
}

class Toolbox {
    /**
     * 当前后端使用的调用协议风格，决定「工具调用修复」文本用哪套方言渲染。
     *
     * 为什么要有它：OpenAI 后端的 arguments 是 JSON，旧行式（`<<< >>>` 定界块、
     * 「冒号后写到行尾」）对它是**反向指导**，模型照着改只会再错一次。
     * 默认 LINE 保持既有行为不变；会话桶按后端覆盖（见 SessionToolboxes）。
     *
     * ⚠️ 它是**快照**：后端可被用户随时切换，值一变就过期。
     * 需要「永远跟着当前后端走」的场景请用 [dispatchStyleProvider]。
     */
    var dispatchStyle: ToolProtocolStyle = ToolProtocolStyle.LINE

    /**
     * 方言解析器（可选）：存在时**优先于** [dispatchStyle]。
     *
     * 为什么需要它：方言取决于「后端 × 会话协议风格」两个维度，且后端能随时被用户切换 ——
     * 把它做成一次性写入的字段，必然出现「切了后端但回执还是旧方言」的过期状态。
     * 解析器在**每次渲染回执时**求值，天然跟随后端变化。
     */
    var dispatchStyleProvider: (() -> ToolProtocolStyle)? = null

    /** 当前生效的方言：解析器优先，否则用快照字段。 */
    fun effectiveDispatchStyle(): ToolProtocolStyle = dispatchStyleProvider?.invoke() ?: dispatchStyle

    /**
     * 工具调用前的钩子链（插件贡献）。
     *
     * 顺序即注册顺序；任一钩子 Deny 立即短路；多个 Rewrite 依次叠加（后者基于前者的参数）。
     * 用 CopyOnWriteArrayList：注册/注销发生在插件启停时（低频），分发在热路径（高频并发读）。
     */
    private val beforeCallHooks = java.util.concurrent.CopyOnWriteArrayList<ToolCallHook>()

    /** 注册钩子，返回撤销句柄（插件被禁用时调用即解绑，不留残余）。 */
    fun addBeforeCallHook(hook: ToolCallHook): () -> Unit {
        beforeCallHooks.add(hook)
        return { beforeCallHooks.remove(hook) }
    }

    fun clearBeforeCallHooks() { beforeCallHooks.clear() }

    fun hookCount(): Int = beforeCallHooks.size

    private val executionGuards = java.util.concurrent.CopyOnWriteArrayList<ToolExecutionGuard>()
    private val executeHooks = java.util.concurrent.CopyOnWriteArrayList<ToolExecuteHook>()
    private val postExecuteHooks = java.util.concurrent.CopyOnWriteArrayList<ToolPostExecuteHook>()
    private val resultHooks = java.util.concurrent.CopyOnWriteArrayList<ToolResultHook>()

    fun addExecutionGuard(guard: ToolExecutionGuard): () -> Unit {
        executionGuards.add(guard)
        return { executionGuards.remove(guard) }
    }

    fun addExecuteHook(hook: ToolExecuteHook): () -> Unit {
        executeHooks.add(hook)
        return { executeHooks.remove(hook) }
    }

    fun addPostExecuteHook(hook: ToolPostExecuteHook): () -> Unit {
        postExecuteHooks.add(hook)
        return { postExecuteHooks.remove(hook) }
    }

    fun addResultHook(hook: ToolResultHook): () -> Unit {
        resultHooks.add(hook)
        return { resultHooks.remove(hook) }
    }

    /**
     * 依次跑钩子链。任何异常/超时都视为放行 —— 钩子是增强，不是阻塞点。
     * 返回最终应使用的参数（可能被改写）。
     */
    private suspend fun applyBeforeCallHooks(name: String, args: JsonObject): HookOutcome {
        var current = args
        for (hook in beforeCallHooks) {
            val decision = try {
                withTimeoutOrNull(HOOK_TIMEOUT_MS) { hook.beforeCall(name, current) }
            } catch (e: Throwable) {
                null
            } ?: continue   // 超时 / 抛错：跳过该钩子，继续后面的
            when (decision) {
                is ToolHookDecision.Deny -> {
                    // 保留传输：忽略对 run_code 的 deny，否则 PTC 会自锁。
                    if (name != ReservedToolNames.RUN_CODE) return HookOutcome.Denied(decision.reason)
                }
                // 改写后的参数会作为最终入参进日志；调用方如果记录了改写前的参数，那一份是过期的。
                is ToolHookDecision.Allow -> decision.rewriteArguments?.let { current = it }
            }
        }
        return HookOutcome.Pass(current)
    }

    private companion object {
        /** 单个钩子的硬超时：钩子是外部脚本，卡住不能连累工具调用。 */
        const val HOOK_TIMEOUT_MS = 5_000L
    }

    private val tools = LinkedHashMap<String, ToolDef>()
    private var contractCache: List<ContractEntry>? = null
    private var namesJsonCache: String? = null

    fun register(tool: ToolDef): Toolbox = apply {
        tools[tool.name] = tool
        contractCache = null
        namesJsonCache = null
    }
    fun registerAll(vararg ts: ToolDef): Toolbox = apply { ts.forEach { register(it) } }
    fun registerAll(ts: Collection<ToolDef>): Toolbox = apply { ts.forEach { register(it) } }
    fun unregister(name: String): Toolbox = apply {
        tools.remove(name)
        contractCache = null
        namesJsonCache = null
    }
    fun get(name: String): ToolDef? = tools[name]
    fun all(): List<ToolDef> = tools.values.toList()
    fun names(): List<String> = tools.keys.toList()

    /**
     * 工具名数组的 JSON 文本（`["a","b"]`），供 JS 引擎注入 `tools` 命名空间。
     * 缓存：run_code 每次执行都要用，工具注册/注销时失效。
     */
    fun namesJson(): String = namesJsonCache ?: buildNamesJson().also { namesJsonCache = it }

    private fun buildNamesJson(): String = buildString {
        append('[')
        tools.keys.forEachIndexed { i, n ->
            if (i > 0) append(',')
            append(JsonPrimitive(n).toString())
        }
        append(']')
    }

    /**
     * 规范化一次的契约快照（按工具名排序、schema 键排序稳定）。
     * 首次调用生成并缓存；注册/注销会使缓存失效。
     */
    fun contractEntries(): List<ContractEntry> {
        contractCache?.let { return it }
        val entries = tools.values
            .map { ContractEntry(it.name, it.description.trim(), false, canonicalizeSchema(it.inputSchema) as JsonObject) }
            .sortedBy { it.name }
        contractCache = entries
        return entries
    }

    /**
     * 分发一次工具调用：name + arguments(JSON 对象)，返回结果文本。
     * 工具不存在或执行抛错都会被捕获并格式化为 `{"error": "..."}` 文本，绝不让 LLM 调用把整个会话打挂。
     */
    suspend fun dispatch(name: String, arguments: JsonObject): String {
        return try {
            executePipeline(name, arguments)
        } catch (err: ToolCallException) {
            notifyResultHooksOnFailure(name, arguments, errorResult(err.message ?: "工具调用失败"))
        } catch (err: kotlinx.coroutines.CancellationException) {
            // ⚠️ 取消**不是**工具失败：用户点了停止 / 会话被取消时，协程取消会以
            // CancellationException 的形式穿透到这里。旧实现落到下面的 catch(Throwable)
            // → handlerFailureMessage → 产出「工具 'run_code' 执行失败：
            // StandaloneCoroutine was cancelled。请检查输入是否合理…」——
            // 模型看到的是「你的参数有问题」，用户看到的是两张卡：一张「已停止（用户中断）」
            // （stopStream 回填）+ 一张这句莫名其妙的英文报错。
            //
            // 正确语义：取消就是取消 —— 原样上抛，让调用方（executeToolAsync / PTC 桥）
            // 按「停止」收尾，不产出任何工具结果（stopStream 已经回填了「已停止（用户中断）」）。
            throw err
        } catch (err: Throwable) {
            notifyResultHooksOnFailure(name, arguments, errorResult(handlerFailureMessage(name, err)))
        }
    }

    /**
     * 失败路径的结果观测。
     *
     * 为什么必须有：`resultHooks` 原本只在 [executePipeline] 末尾触发，而那里是**成功**路径 ——
     * 工具抛错 / 被守卫拒绝 / schema 不合规时，观测者一条都收不到。
     * 对「审计 / 面包屑」这类消费者来说，失败恰恰是最该被看到的一侧：
     * 插件只能记下「某工具开始过」，却永远不知道它炸了，等于半盲。
     *
     * 只在**异常分支**补发，成功路径仍由管线末尾统一触发 —— 两条路各自恰好一次，不会重复。
     *
     * 观测者本身抛错只记日志：它改不了结果，也不该影响主链（同 [ToolResultHook] 的约定）。
     */
    private fun notifyResultHooksOnFailure(name: String, arguments: JsonObject, result: String): String {
        for (hook in resultHooks) {
            try {
                hook.onResult(name, arguments, result)
            } catch (err: Throwable) {
                System.err.println("Toolbox result hook failed for " + name + ": " + err.message)
            }
        }
        return result
    }

    /**
     * 固定顺序的公共管线：schema → pre-execute → guard → execute 环绕 →
     * 工具本体 → post-execute → result 观测。两个分发入口只负责各自的错误表达。
     */
    private suspend fun executePipeline(name: String, arguments: JsonObject): String {
        val t = tools[name] ?: throw ToolCallException(name, ToolRepair.unknownTool(name, tools.keys))
        // 校验不可插拔，且先于 pre-execute，避免插件替模型修好非法调用。
        val problems = JsonSchemaSubset.validate(t.inputSchema, arguments)
        if (problems.isNotEmpty()) {
            throw ToolCallException(name, ToolRepair.invalidArguments(name, t, problems, effectiveDispatchStyle()))
        }
        val finalArgs = when (val outcome = applyBeforeCallHooks(name, arguments)) {
            is HookOutcome.Denied -> throw ToolCallException(name, outcome.reason)
            is HookOutcome.Pass -> outcome.arguments
        }
        for (guard in executionGuards) {
            guard.check(name, finalArgs)?.let { reason ->
                if (reason.isNotEmpty()) throw ToolCallException(name, reason)
            }
        }

        var execute: suspend () -> String = { t.handler(finalArgs) }
        for (hook in executeHooks.asReversed()) {
            val next = execute
            execute = { hook.aroundExecute(name, finalArgs, next) }
        }
        val rawResult = execute()
        val finalResult = postExecuteHooks.fold(rawResult) { result, hook ->
            try {
                hook.afterExecute(name, finalArgs, result)
            } catch (err: Throwable) {
                System.err.println("Toolbox post-execute hook failed for " + name + ": " + err.message)
                result
            }
        }
        for (hook in resultHooks) {
            try {
                hook.onResult(name, finalArgs, finalResult)
            } catch (err: Throwable) {
                System.err.println("Toolbox result hook failed for " + name + ": " + err.message)
            }
        }
        return finalResult
    }
    /**
     * 便捷：解析 arguments JSON 字符串后分发。
     * 解析失败不再向上抛（避免整条会话被打挂），而是返回正确转义的错误 JSON，
     * 引导模型重新以合法 JSON 调用（自愈）。
     */
    suspend fun dispatch(name: String, argumentsJson: String): String {
        val args = runCatching { parseToolArguments(argumentsJson) }
            .getOrElse { e ->
                val msg = (e as? ToolArgsParseException)?.message
                    ?: "工具参数解析失败：${e.message ?: e::class.simpleName}"
                return errorResult(ToolRepair.parseError(name, msg, tools[name], effectiveDispatchStyle()))
            }
        return dispatch(name, args)
    }

    /**
     * 严格分发（PTC 程序内调用）：失败抛 [ToolCallException]（对齐 dsh 的 ToolCallError），
     * 让程序里的 try/catch 真正可用；未知工具 / 参数解析失败 / schema 违规 / handler 抛错同一契约。
     */
    suspend fun dispatchOrThrow(name: String, argumentsJson: String): String {
        val args = try {
            parseToolArguments(argumentsJson)
        } catch (e: ToolArgsParseException) {
            throw ToolCallException(name, ToolRepair.parseError(name, e.message ?: "工具参数解析失败", tools[name], effectiveDispatchStyle()), e)
        }
        return dispatchOrThrow(name, args)
    }

    /** 严格分发（已解析的 JSON 对象）。 */
    suspend fun dispatchOrThrow(name: String, arguments: JsonObject): String {
        return try {
            executePipeline(name, arguments)
        } catch (err: ToolCallException) {
            throw err
        } catch (err: Throwable) {
            throw ToolCallException(name, err.message ?: err::class.simpleName ?: "tool failed", err)
        }
    }
}

/**
 * 「工具编译器」：把 [ToolDef] 列表编译成不同 LLM / 协议所需的工具定义 JSON。
 */
object ToolCompiler {
    /**
     * OpenAI / DeepSeek 兼容的 `tools` 数组（function calling 格式）。
     *
     * @param strict 是否启用 OpenAI 严格模式（structured output / 约束生成）。
     *   启用时会附加 `"strict": true` 并将 schema 规范化为严格兼容形态
     *   （顶层与嵌套对象均 `additionalProperties: false`、所有属性移入 `required`），
     *   由解码端保证输出合法 JSON，从根源消除转义错误（对应项目方案 1）。
     *   注意：严格模式要求所有属性必填，且依赖提供方支持（DeepSeek 兼容性不确定），
     *   故默认关闭；开启前请确认目标模型支持 strict tool calls。
     */
    fun toOpenAi(tools: List<ToolDef>, strict: Boolean = false): JsonArray = buildJsonArray {
        // 按名字排序：`tools` 数组在请求里排在 messages 之前，它的字节序一变，
        // 后面整段消息历史都无法命中前缀缓存。调用方传什么顺序都不该影响缓存命中，
        // 名字才是集合成员的身份（见 docs/prefix-cache.md②）。
        tools.sortedBy { it.name }.forEach { t ->
            addJsonObject {
                put("type", "function")
                putJsonObject("function") {
                    put("name", t.name)
                    put("description", t.description)
                    if (strict) {
                        put("strict", true)
                        put("parameters", t.inputSchema.strictifySchema())
                    } else {
                        put("parameters", t.inputSchema)
                    }
                }
            }
        }
    }

    /** MCP（Model Context Protocol）的 tools 数组。 */
    fun toMcp(tools: List<ToolDef>): JsonArray = buildJsonArray {
        tools.forEach { t ->
            addJsonObject {
                put("name", t.name)
                put("description", t.description)
                put("inputSchema", t.inputSchema)
            }
        }
    }

    /** MCP `tools/list` 响应的 `tools` 字段。 */
    fun toMcpToolsList(tools: List<ToolDef>): JsonObject = buildJsonObject {
        putJsonArray("tools") {
        tools.forEach { t ->
            addJsonObject {
                put("name", t.name)
                put("description", t.description)
                put("inputSchema", t.inputSchema)
            }
        }
    }
}

/**
 * 将 JSON Schema 规范化为 OpenAI 严格模式兼容形态（递归）：
 *  - `object` 类型：复制其余字段，`properties` 递归规范化，所有属性名移入 `required`，
 *    追加 `additionalProperties: false`
 *  - `array` 类型：`items` 递归规范化
 *  - 其他类型：原样复制
 * 这保证启用 [ToolCompiler.toOpenAi] 的 `strict` 时 schema 满足「全必填 + 无额外属性」约束。
 */
private fun JsonObject.strictifySchema(): JsonObject = buildJsonObject {
    val type = this@strictifySchema["type"]?.jsonPrimitive?.content
    // 先复制除 properties/required 外的字段（required 由本函数重新计算）
    this@strictifySchema.forEach { (k, v) ->
        if (k != "properties" && k != "required") put(k, v)
    }
    when (type) {
        "object" -> {
            val props = this@strictifySchema["properties"]?.jsonObject ?: JsonObject(emptyMap())
            putJsonObject("properties") {
                props.forEach { (pk, pv) -> put(pk, pv.jsonObject.strictifySchema()) }
            }
            putJsonArray("required") { props.keys.forEach { add(it) } }
            put("additionalProperties", false)
        }
        "array" -> {
            this@strictifySchema["items"]?.jsonObject?.let { put("items", it.strictifySchema()) }
        }
        else -> Unit
    }
}

    /**
     * DeepSeek 逆向后端专用：把工具编译成 OpenAI function calling 的 `tools` JSON 数组文本，
     * 直接注入到 system prompt（DeepSeek 不支持原生 tools 参数，只能以文本形式对齐发送格式）。
     *
     * 产物与 [toOpenAi] 完全一致：`[{"type":"function","function":{"name","description","parameters"}}]`，
     * 只是序列化为字符串，**不再包裹 markdown 代码块、不再逐工具分段**——真正实现「function calling
     * 发送格式」与 OpenAI 对齐，模型看到的就是一份标准 OpenAI `tools` 数组。
     */
    fun toOpenAiTools(tools: List<ToolDef>, strict: Boolean = false): String =
        PrettyJson.encodeToString(JsonElement.serializer(), toOpenAi(tools, strict))

    /**
     * 纯文本工具清单（零 JSON），直接注入 system prompt。
     *
     * 格式：
     * ```
     * [工具清单]
     * - read_file: 读取文件...
     *     参数: path(必填) 文件路径; start_line(可选) 起始行号; ...
     * - write_file: 写入文件...
     *     参数: path(必填) 文件路径; content(必填) 要写入的内容; ...
     * ```
     * 每工具一行描述 + 一行参数表；参数「名(必填/可选) 说明（值格式提示）」分号分隔。
     *
     * **值格式提示必须与调用协议一致**：中文四行协议（LINE 档）把所有参数写进「数据」
     * 标签下的一个 JSON 对象；XML 说「写在 parameter 标签之间」；JSON 说「写进 arguments」。
     * 否则模型会同时看到两套互相冲突的值写法（指南教 XML、参数表却教另一套）。
     *
     * @param style 调用协议风格；默认 [ToolProtocolStyle.LINE]（中文四行协议）。
     */
    fun toProtocolTools(
        tools: List<ToolDef>,
        style: ToolProtocolStyle = ToolProtocolStyle.LINE,
    ): String {
        // 先按**名字**排序再渲染：清单会整段进 system prompt，顺序一变等于把缓存前缀
        // 打断在工具清单处（其后几万 token 全部失效）。名字是集合成员的身份，传入顺序不是。
        // 与 core 的 stableModelTools 同一口径（这里再排一次，两个模块互不依赖）。
        val sb = StringBuilder("[工具清单]\n")
        for (t in tools.sortedBy { it.name }) {
            sb.append("- ").append(t.name).append(": ")
                .append(t.description.replace('\n', ' ').trim()).append('\n')
            if (t.parameters.isNotEmpty()) {
                val params = t.parameters.entries.sortedBy { it.key }.map { (k, v) ->
                    val req = if (v.required) "必填" else "可选"
                    val suffix = when {
                        style == ToolProtocolStyle.XML && v.multiLine ->
                            "（多行内容直接写在 `<$k>` 标签之间，无需定界块）"
                        style == ToolProtocolStyle.XML &&
                            (v.type == ParamType.ARRAY || v.type == ParamType.OBJECT || v.type == ParamType.JSON) ->
                            "（数组/对象写成 JSON 原文，放在 parameter name=\"$k\" 的标签之间）"
                        style == ToolProtocolStyle.XML ->
                            "（值写在 parameter name=\"$k\" 的标签之间）"
                        // JSON 协议：所有参数都收在调用对象的 arguments 字段里，
                        // 值按 JSON 类型写（字符串必须加双引号并转义），与中文四行协议
                        // 「写进『数据』标签下的一个 JSON 对象」是两套口径，不能混教。
                        style == ToolProtocolStyle.JSON && v.multiLine ->
                            "（写进 arguments 的 JSON 字符串，换行用 \\n 转义）"
                        style == ToolProtocolStyle.JSON &&
                            (v.type == ParamType.ARRAY || v.type == ParamType.OBJECT || v.type == ParamType.JSON) ->
                            "（arguments 中的 JSON 数组/对象值）"
                        style == ToolProtocolStyle.JSON ->
                            "（arguments 中的 JSON 值：字符串需加双引号并转义）"
                        // 原生 function calling：参数由 tools 里的 function 声明承载，
                        // 值仍是 JSON（字符串加双引号并转义）——但没有 name/arguments 信封。
                        style == ToolProtocolStyle.FUNCTION_CALLING && v.multiLine ->
                            "（arguments 里的 JSON 字符串，换行用 \\n 转义）"
                        style == ToolProtocolStyle.FUNCTION_CALLING &&
                            (v.type == ParamType.ARRAY || v.type == ParamType.OBJECT || v.type == ParamType.JSON) ->
                            "（arguments 中的 JSON 数组/对象值）"
                        style == ToolProtocolStyle.FUNCTION_CALLING ->
                            "（arguments 中的 JSON 值：字符串需加双引号并转义）"
                        // 中文四行协议（LINE 档）：所有参数写进「数据」标签下的一个 JSON 对象，
                        // 值按 JSON 规则转义（字符串加双引号、换行用 \n），多行/单行一视同仁。
                        v.multiLine -> "（写进「数据」标签的 JSON 对象；多行字符串用 \\n 转义）"
                        else -> "（写进「数据」标签的 JSON 对象；字符串加双引号并转义）"
                    }
                    "$k($req) ${v.description.replace('\n', ' ').trim()}$suffix"
                }.joinToString("; ")
                sb.append("    参数: ").append(params).append('\n')
            }
        }
        return sb.toString()
    }

    /**
     * [toProtocolTools] 的旧名（历史命名：该函数原名只服务于行式协议，后扩展出多套协议）。
     *
     * 保留委托而非直接删除，是为了不打断既有调用方（AgentOrchestrator、测试等）的编译；
     * 新代码请用 [toProtocolTools]。
     */
    @Deprecated("改名以免误导：该函数同时支持中文四行/XML/JSON/原生 FC，请用 toProtocolTools",
        ReplaceWith("toProtocolTools(tools, style)"))
    fun toLineProtocolTools(
        tools: List<ToolDef>,
        style: ToolProtocolStyle = ToolProtocolStyle.LINE,
    ): String = toProtocolTools(tools, style)
}

/**
 * 工具清单的值格式提示风格（须与当前调用协议一致，见 [ToolCompiler.toProtocolTools]）。
 *
 * LINE：**中文四行协议**（历史枚举名，代表「LINE 档」这个用户可选的槽位）。调用以
 * 「这是调用 / 轮次 / 数据 / 作用」四标签输出，参数值写进「数据」标签下的一个 JSON 对象。
 * 旧 `tool_call:` + `<<< >>>` 行式协议已彻底弃用，本枚举值不再代表它。
 *
 * JSON：调用以 `{"name":...,"arguments":{...}}` 对象输出，参数值写在 arguments 里，按 JSON 类型规则转义。
 *
 * FUNCTION_CALLING：**原生 function calling 后端**（OpenAI 兼容 / LiteRT / MNN）。
 * 模型发的是 `tools` 参数里的原生 tool_call，arguments 是 JSON 对象 —— 值按 JSON 规则转义，
 * 但**没有**「name/arguments 信封」，也没有正文里的协议文本。
 * 与 JSON 的差别只在信封：JSON 那套教的是「在正文里写一个调用对象」，
 * 对原生后端是错的（模型照着写正文不会产生调用）。
 */
enum class ToolProtocolStyle { LINE, XML, JSON, FUNCTION_CALLING }
