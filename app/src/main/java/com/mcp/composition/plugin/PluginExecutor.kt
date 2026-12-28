package com.mcp.composition.plugin

import android.content.Context
import com.mcp.LogStore
import com.mcp.mcpbridge.McpClient
import com.mcp.mcpbridge.McpHttpSender
import com.mcp.serialization.McpJson
import com.mcp.toolbox.ParamSpec
import com.mcp.toolbox.ParamType
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.InputStream

/**
 * 工具执行方式 —— 能力声明里 impl.kind 的解析结果。
 *
 * 三种实现对应三种「插件怎么干活」，全部复用仓库里已有的通道：
 *  - [Script]：脚本经 stdin 交给 PRoot 里的解释器（等价 SkillManager.registerScriptTools 的做法）；
 *  - [Mcp]：远程 / 本机 MCP 服务器上的某个工具（复用 mcp-bridge 的 McpClient）；
 *  - [Static]：无外部依赖的确定性计算，直接回一段文本（给「模板/常量」类插件用）。
 */
sealed class PluginImpl {
    /** 脚本执行。entry 相对插件根目录；interpreter 取 bash / sh / python3 / node。 */
    data class Script(
        val entry: String,
        val interpreter: String = "bash",
        /** 参数按声明顺序作为位置参数传入时的超时（秒）。 */
        val timeoutSeconds: Long = 300,
    ) : PluginImpl()

    /** 转发到 MCP 服务器上的工具。serverId 与 mcp.json 里的 id 对应。 */
    data class Mcp(
        val serverId: String,
        val toolName: String,
        val url: String,
        val token: String = "",
        val trustSelfSigned: Boolean = false,
    ) : PluginImpl()

    /** 常量文本回显：output 里可用 {param} 占位。 */
    data class Static(val output: String) : PluginImpl()

    companion object {
        /** 从 impl JSON 解析；未知 kind 返回 null（该工具不注册，详情页提示）。 */
        fun fromJson(impl: JsonObject?, servers: Map<String, PluginMcpServer>): PluginImpl? {
            if (impl == null) return null
            val kind = impl["kind"]?.jsonPrimitive?.contentOrNullSafe()?.lowercase() ?: return null
            return when (kind) {
                "script" -> {
                    val entry = impl["entry"]?.jsonPrimitive?.contentOrNullSafe()?.trim()
                    if (entry.isNullOrBlank()) null else Script(
                        entry = entry,
                        interpreter = impl["interpreter"]?.jsonPrimitive?.contentOrNullSafe()?.lowercase() ?: "bash",
                        timeoutSeconds = (impl["timeout"]?.jsonPrimitive?.contentOrNullSafe()?.toLongOrNull() ?: 300L),
                    )
                }
                "mcp" -> {
                    val serverId = impl["server"]?.jsonPrimitive?.contentOrNullSafe() ?: ""
                    val toolName = impl["tool"]?.jsonPrimitive?.contentOrNullSafe() ?: ""
                    val server = servers[serverId]
                    if (server == null || toolName.isBlank()) null else Mcp(
                        serverId = serverId,
                        toolName = toolName,
                        url = server.url,
                        token = server.token,
                        trustSelfSigned = server.trustSelfSigned,
                    )
                }
                "static" -> Static(impl["output"]?.jsonPrimitive?.contentOrNullSafe() ?: "")
                else -> null
            }
        }
    }
}

private fun JsonElement.contentOrNullSafe(): String? = runCatching {
    val p = this.jsonPrimitive
    p.content
}.getOrNull()

/**
 * 把 dsh 风格的参数 schema（`parameters: { x: { type, required, description } }`）
 * 转成这个仓库的 [ParamSpec]。
 *
 * dsh 的 ParameterSchemaSpec 与我们的 DSL 语义几乎一一对应，所以**不需要翻译层设计**，
 * 只有两处差异需要对齐：
 *  - dsh 的 required 缺省是 false（可选），我们是 true（必填）→ 必须显式读，缺省给 false；
 *  - dsh 支持 enum 字面量约束，我们的 [ParamSpec.enumValues] 正好对应。
 */
object PluginParams {

    /** 顶层 parameters 对象 → 参数列表（顺序即 JSON 里的书写顺序）。 */
    fun convert(parameters: JsonElement?): List<ParamSpec> {
        val obj = runCatching { parameters?.jsonObject }.getOrNull() ?: return emptyList()
        val out = mutableListOf<ParamSpec>()
        for (key in obj.keys) {
            val spec = runCatching { obj[key]!!.jsonObject }.getOrNull()
            out.add(convertOne(key, spec))
        }
        return out
    }

    private fun convertOne(name: String, spec: JsonObject?): ParamSpec {
        val typeStr = spec?.get("type")?.jsonPrimitive?.contentOrNullSafe()?.lowercase() ?: "string"
        val description = spec?.get("description")?.jsonPrimitive?.contentOrNullSafe() ?: ""
        // dsh 语义：未声明 required 即可选。这里必须显式读，否则会把可选参数当必填。
        val required = spec?.get("required")?.let { el ->
            runCatching { el.jsonPrimitive.booleanOrNull }.getOrNull()
        } ?: false
        val enumValues = runCatching {
            (spec?.get("enum") as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNullSafe() }
        }.getOrNull() ?: emptyList()
        val itemsType = runCatching {
            (spec?.get("items") as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNullSafe()
        }.getOrNull()

        val type = when (typeStr) {
            "integer" -> ParamType.INTEGER
            "number" -> ParamType.NUMBER
            "boolean" -> ParamType.BOOLEAN
            "array" -> ParamType.ARRAY
            "object" -> ParamType.OBJECT
            else -> ParamType.STRING
        }
        val items = when (itemsType?.lowercase()) {
            "integer" -> ParamType.INTEGER
            "number" -> ParamType.NUMBER
            "boolean" -> ParamType.BOOLEAN
            "object" -> ParamType.OBJECT
            null -> null
            else -> ParamType.STRING
        }
        // 元素是对象时，把 items.properties 一并翻译过来。
        //
        // 为什么必须做：ParamSpec.items 只表达「元素是 object」，元素**里面有哪些字段**
        // 全靠 elementProperties；不翻译的话生成的 schema 就是裸 "items": {"type":"object"}，
        // 校验器对空 properties 不做任何约束，于是接口层把「元素是对象」误报成
        // 「期望 string，实际 object」—— 真机表现是 redteam_asset_add 的 names/ports
        // 永远传不进去（传对象被拒、传字符串被静默丢弃，还返回 names: 0 不报错）。
        val elementProps = if (items == ParamType.OBJECT) {
            val props = runCatching { (spec?.get("items") as? JsonObject)?.get("properties")?.jsonObject }.getOrNull()
            if (props == null) emptyMap() else props.keys.associateWith { k ->
                convertOne(k, runCatching { props[k]!!.jsonObject }.getOrNull())
            }
        } else {
            emptyMap()
        }
        return ParamSpec(
            name = name,
            type = type,
            description = description,
            required = required,
            enumValues = enumValues,
            items = items,
            elementProperties = elementProps,
        )
    }
}

/**
 * 插件工具构造器：把「能力声明 + 执行方式」拼成可注册的 [ToolDef]。
 *
 * 全仓库工具注册只有一个出口（[com.mcp.toolbox.Toolbox.register]），插件工具也必须走它，
 * 这样预设白名单（Preset.allows）、工具开关（ToolPrefs）与 PTC 的 tools.* 命名空间自动生效，
 * 不需要为插件再写一套门控。
 */
object PluginExecutor {

    /**
     * 构造一个插件工具。
     *
     * @param pluginId 插件 id（用于日志与冲突诊断）
     * @param toolName 最终注册名（宿主已做去重与净化）
     * @param spec     能力声明里的工具
     * @param impl     执行方式
     * @param pluginRoot 插件根目录（脚本 entry 相对它解析）
     */
    /**
     * 把一条 `hooks[]` 声明包成 [com.mcp.toolbox.ToolCallHook]。
     *
     * 执行通道与工具完全一致（script 走 PRoot、mcp 走远程、static 走常量），
     * 但**入参契约不同**：钩子拿到的是整次调用（tool + arguments）的 JSON，
     * 而不是按声明顺序的位置参数 —— 钩子要知道自己拦的是哪个工具。
     *
     * 任何失败（脚本不存在、退出码非 0、输出不是合法 JSON）都返回放行：
     * 钩子是增强项，不能因为一个写坏的钩子把工具链整体拖死。
     */
    fun buildHook(
        context: Context,
        pluginId: String,
        spec: PluginHookSpec,
        impl: PluginImpl,
        pluginRoot: File,
        runBash: (String, Long) -> String,
    ): com.mcp.toolbox.ToolCallHook = com.mcp.toolbox.ToolCallHook { toolName, arguments ->
        if (!spec.matches(toolName)) return@ToolCallHook com.mcp.toolbox.ToolHookDecision.Allow()
        val payload = buildJsonObject {
            put("tool", kotlinx.serialization.json.JsonPrimitive(toolName))
            put("arguments", arguments)
        }.toString()
        val output = try {
            when (impl) {
                is PluginImpl.Script -> {
                    val script = entryFile(pluginRoot, impl.entry)
                    if (script == null) {
                        LogStore.w("PLUGIN", "钩子脚本不存在，按放行处理: " + pluginId + " / " + impl.entry)
                        return@ToolCallHook com.mcp.toolbox.ToolHookDecision.Allow()
                    }
                    // 钩子不需要位置参数：payload 走 stdin，脚本用 json.load(sys.stdin) 读取。
                    // 钩子在「某次工具调用」里执行，带上发起方会话，插件才能按会话做隔离（如按会话计数拦截）。
                    runBash(
                        withSessionEnv(buildPayloadInvocation(impl.interpreter, script.absolutePath, payload, cwd = pluginRoot.absolutePath)),
                        impl.timeoutSeconds,
                    )
                }
                is PluginImpl.Mcp -> {
                    val sender = McpHttpSender(impl.url, impl.token, trustSelfSigned = impl.trustSelfSigned)
                    val client = McpClient(impl.serverId, sender.asSender())
                    client.callTool(impl.toolName, buildJsonObject { put("payload", kotlinx.serialization.json.JsonPrimitive(payload)) })
                }
                is PluginImpl.Static -> impl.output
            }
        } catch (e: Throwable) {
            LogStore.w("PLUGIN", "钩子执行失败，按放行处理: " + pluginId + ": " + e.message)
            return@ToolCallHook com.mcp.toolbox.ToolHookDecision.Allow()
        }
        parseHookDecision(output, pluginId)
    }

    /**
     * 拉一次面板数据（docs/plugin-ui-extension.md §4）。
     *
     * 与工具/钩子共用三条执行通道，区别只在**入参**：面板要的是 `{action, panel, ...}`
     * 这种请求 JSON，而不是位置参数。
     *
     * 返回 null 表示「拿不到数据」（脚本不存在 / 执行报错 / 输出为空），
     * 调用方据此显示错误占位 —— 这里不抛异常，面板坏了不能影响聊天页。
     */
    suspend fun renderPanel(
        context: Context,
        pluginId: String,
        panelId: String,
        impl: PluginImpl,
        pluginRoot: File,
        runBash: (String, Long) -> String,
        press: com.mcp.composition.plugin.PluginUiPress? = null,
    ): String? {
        val request = buildJsonObject {
            put("action", kotlinx.serialization.json.JsonPrimitive(if (press == null) "render" else "press"))
            put("panel", kotlinx.serialization.json.JsonPrimitive(panelId))
            if (press != null) {
                put("id", kotlinx.serialization.json.JsonPrimitive(press.buttonId))
            }
        }.toString()
        return try {
            when (impl) {
                is PluginImpl.Script -> {
                    val script = entryFile(pluginRoot, impl.entry)
                    if (script == null) {
                        LogStore.w("PLUGIN", "面板脚本不存在: " + pluginId + " / " + impl.entry)
                        return null
                    }
                    withContext(Dispatchers.IO) {
                        runBash(
                            withSessionEnv(
                                buildPayloadInvocation(impl.interpreter, script.absolutePath, request, cwd = pluginRoot.absolutePath),
                            ),
                            impl.timeoutSeconds,
                        )
                    }
                }
                is PluginImpl.Mcp -> {
                    val sender = McpHttpSender(impl.url, impl.token, trustSelfSigned = impl.trustSelfSigned)
                    val client = McpClient(impl.serverId, sender.asSender())
                    client.callTool(impl.toolName, buildJsonObject { put("payload", kotlinx.serialization.json.JsonPrimitive(request)) })
                }
                is PluginImpl.Static -> impl.output
            }
        } catch (e: Throwable) {
            LogStore.w("PLUGIN", "面板取数失败: " + pluginId + ": " + e.message)
            null
        }
    }

    /** 把脚本经 stdin 交给解释器执行（不带位置参数）。 */
    fun buildStdinInvocation(interpreter: String, scriptBody: String): String {
        return when (interpreter) {
            "python3", "python" -> "python3 - <<'SCRIPT_EOF'\n" + scriptBody + "\nSCRIPT_EOF"
            "node" -> "node - <<'SCRIPT_EOF'\n" + scriptBody + "\nSCRIPT_EOF"
            "sh" -> "sh -s <<'SCRIPT_EOF'\n" + scriptBody + "\nSCRIPT_EOF"
            else -> "bash -s <<'SCRIPT_EOF'\n" + scriptBody + "\nSCRIPT_EOF"
        }
    }

    /**
     * 把脚本交给解释器执行，**同时**把一段 JSON 请求从 stdin 递进去。
     *
     * ## 为什么不能用 [buildStdinInvocation] 再在末尾追加一行
     *
     * 那个写法看着很自然（`bash -s <<'EOF' … EOF` 后面跟一行 JSON），实际是坏的：
     * heredoc 把**脚本本身**喂给了解释器的 stdin，追加在 `EOF` 之后的那行 JSON
     * 会被 bash 当成**下一条要执行的命令**，于是报 `{call:resolveTarget}: command not found`，
     * 而脚本从 stdin 只读到 EOF 为止，`json.load(sys.stdin)` 直接抛异常。
     * 真机现场：插件一接管 fs，所有文件工具立刻报「脚本答复缺少布尔字段 ok」。
     *
     * ## 现在的做法
     *
     * 脚本体改走 `-c` / `-e`（和 [buildInvocation] 同一条通道，那边已经在生产里跑了很久），
     * **stdin 整个留给请求 JSON**，脚本里照旧写 `json.load(sys.stdin)` / `read -r line`。
     *
     * ## 定界符为什么是随机的
     *
     * heredoc 的结束行是逐字匹配的：请求里只要出现一行恰好等于定界符，后面内容就会被截断
     * （工具参数里有大段文本，撞上不是不可能）。每次拼一个随机后缀，撞上的概率可以忽略。
     */
    fun buildPayloadInvocation(
        interpreter: String,
        scriptPath: String,
        payload: String,
        launcher: String? = null,
        /** 可选：执行前 cd 进去的目录（插件通道传插件根，让相对路径指向插件自己而不是 PRoot 的 /）。 */
        cwd: String? = null,
    ): String {
        val delimiter = "DSH_PAYLOAD_" + java.util.UUID.randomUUID().toString().replace("-", "")
        // 传**文件路径**而不是脚本体内容：
        //
        // python 的 `-c` 模式下 `__file__` 是 None（stdin 模式下是字符串 "<stdin>"），
        // 而插件脚本普遍靠 `os.path.dirname(__file__)` 定位自己的数据目录。
        // 真机现场：示例插件在 `-c` 下直接 NameError: name '__file__' is not defined。
        // 按路径执行时 `__file__` 才是真实路径，插件写法不用迁就宿主的传参方式。
        //
        // scriptPath 必须是**来宾可见**的路径（PRoot 里 /data/user/0/com.mcp 与 /host/app 都可）。
        val launch = launcher ?: when (interpreter) {
            "python3", "python" -> "python3"
            "node" -> "node"
            "sh" -> "sh"
            else -> "bash"
        }
        val run = launch + " " + shellQuote(scriptPath) + " <<'" + delimiter + "'\n" + payload + "\n" + delimiter
        val dir = cwd?.trim()
        // 整条命令（含 heredoc）拼好之后再在前面加 cd：heredoc 的正文属于同一条命令行，
        // 写成 `cd X && python3 s.py <<'D'` 时 stdin 仍然递给 python，不是递给 cd。
        return if (dir.isNullOrEmpty()) run else "cd " + shellQuote(dir) + " && " + run
    }

    /**
     * 解析钩子脚本输出。容错要点：脚本可能顺手 print 了别的东西，
     * 因此取**最后一个能解析成 JSON 对象的行**；都没有就放行。
     */
    fun parseHookDecision(output: String, pluginId: String = ""): com.mcp.toolbox.ToolHookDecision {
        val lines = output.lines().map { it.trim() }.filter { it.startsWith("{") }
        for (line in lines.reversed()) {
            val obj = runCatching { McpJson.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
            when (obj["action"]?.jsonPrimitive?.contentOrNullSafe()) {
                "deny" -> {
                    val reason = obj["reason"]?.jsonPrimitive?.contentOrNullSafe()?.trim()
                        ?.takeIf { it.isNotEmpty() } ?: "调用被插件拦截"
                    return com.mcp.toolbox.ToolHookDecision.Deny(reason)
                }
                "rewrite" -> {
                    val args = runCatching { obj["arguments"]?.jsonObject }.getOrNull()
                    return com.mcp.toolbox.ToolHookDecision.Allow(args)
                }
                "allow" -> return com.mcp.toolbox.ToolHookDecision.Allow()
            }
        }
        if (pluginId.isNotBlank() && output.isNotBlank()) {
            LogStore.w("PLUGIN", "钩子输出无法解析为 allow/deny/rewrite，按放行处理: " + pluginId)
        }
        return com.mcp.toolbox.ToolHookDecision.Allow()
    }

    fun build(
        context: Context,
        pluginId: String,
        toolName: String,
        spec: PluginToolSpec,
        impl: PluginImpl,
        pluginRoot: File,
        runBash: (String, Long) -> String,
    ): ToolDef = tool(toolName) {
        description = "[" + pluginId + "] " + spec.description.ifBlank { spec.name }
        for (p in PluginParams.convert(spec.rawParameters)) {
            when (p.type) {
                ParamType.INTEGER -> integer(p.name) { description = p.description; required = p.required }
                ParamType.NUMBER -> number(p.name) { description = p.description; required = p.required }
                ParamType.BOOLEAN -> boolean(p.name) { description = p.description; required = p.required }
                // 数组 / 对象不能落到 string：能力声明里 `type: array`（如 files: string[]）
                // 一旦被声明成 string，模型会把 JSON 数组转义成字符串传进来，脚本收到的是
                // `["a","b"]` 这段字面量。类型必须按声明还原。
                ParamType.ARRAY -> array(
                    p.name,
                    p.items ?: ParamType.STRING,
                    description = p.description,
                    required = p.required,
                )
                ParamType.OBJECT -> obj(p.name) {
                    description = p.description
                    required = p.required
                }
                ParamType.JSON -> json(p.name) { description = p.description; required = p.required }
                else -> string(p.name) { this.description = p.description; required = p.required }
            }
        }
        handler { args ->
            withContext(Dispatchers.IO) {
                runCatching {
                    when (impl) {
                        is PluginImpl.Script -> {
                            val paramNames = PluginParams.convert(spec.rawParameters).map { it.name }
                            val argList = paramNames.map { n -> argText(args[n]) }
                            val script = entryFile(pluginRoot, impl.entry)
                                ?: return@runCatching errorJson("脚本不存在: " + impl.entry)
                            // 会话身份以环境变量形式挂在命令前（取不到就不挂，绝不因此让工具失败）。
                            val invocation = withSessionEnv(buildScriptInvocation(impl.interpreter, script.absolutePath, argList, pluginRoot.absolutePath))
                            runBash(invocation, impl.timeoutSeconds)
                        }
                        is PluginImpl.Mcp -> {
                            val sender = McpHttpSender(impl.url, impl.token, trustSelfSigned = impl.trustSelfSigned)
                            val client = McpClient(impl.serverId, sender.asSender())
                            client.callTool(impl.toolName, args)
                        }
                        is PluginImpl.Static -> {
                            var text = impl.output
                            for ((k, v) in args) {
                                text = text.replace("{" + k + "}", argText(v))
                            }
                            text
                        }
                    }
                }.getOrElse { e ->
                    LogStore.w("PLUGIN", "插件工具 " + toolName + " 执行失败: " + (e.message ?: e.javaClass.simpleName))
                    errorJson("执行插件工具失败: " + (e.message ?: e.javaClass.simpleName))
                }
            }
        }
    }

    /**
     * 读插件目录里的脚本文件；不存在或越界返回 null。
     *
     * 含 `..` 的 entry 一律拒绝（此前是 `replace("..", "")` 静默改写：`scripts/../x`
     * 会悄悄变成 `scripts/x`，路径语义与声明不一致，也给了越界的想象空间）。
     * 二次校验 canonicalPath，防符号链接把脚本指到插件目录外。
     */
    fun readEntry(root: File, entry: String): String? {
        val f = entryFile(root, entry) ?: return null
        return runCatching {
            f.readText().replace("\r\n", "\n").replace('\r', '\n')
        }.getOrNull()
    }

    /**
     * 把 entry 解析成插件目录内的真实文件；越界（含 `..`、符号链接指到目录外）一律返回 null。
     *
     * 与 [readEntry] 的区别：只需要路径、不需要内容的场景（例如按路径执行脚本）用它，
     * 免得为了拿一个路径先把整份脚本读进内存。
     */
    fun entryFile(root: File, entry: String): File? {
        if (entry.contains("..")) return null
        val f = File(root, entry.removePrefix("/"))
        if (!f.isFile) return null
        if (!f.canonicalPath.startsWith(root.canonicalPath + File.separator)) return null
        return f
    }

    /**
     * 会话身份环境变量名：插件脚本从这里读出「我这次是替哪个会话干活」。
     *
     * 值取自 [com.mcp.ptc.currentSessionId]（执行期上下文优先，回退进程级绑定），
     * 因此钩子 / 面板 / 工具在自己的调用链里读到的都是**发起方**会话，不是最后一个绑定的那个。
     *
     * 为什么用环境变量而不是位置参数或 stdin：
     *  - 位置参数是插件的公开契约（能力声明里的 `parameters` 顺序），塞进去会破坏现有 27 个工具；
     *  - stdin 已经整段分给了请求 JSON（[buildPayloadInvocation]）；
     *  - `VAR=值 命令` 前缀对 bash / sh / python3 / node 一视同仁，且不改任何既有拼接与转义。
     */
    const val SESSION_ENV_NAME: String = "PLUGIN_SESSION_ID"

    /**
     * 给一条拼好的执行命令加上会话身份环境变量前缀。
     *
     * 取不到会话（null / 空串 / 全空白）时**原样返回**：插件的正常执行绝不能因为
     * 「这次调用没有会话上下文」而失败 —— 脚本侧一律用 `os.environ.get("PLUGIN_SESSION_ID")`
     * 兜底（见 docs/plugin-system.md 的「脚本能拿到什么环境变量」）。
     *
     * 值经 [shellQuote] 单引号转义（会话 id 里出现空格、引号也不会把命令拆断）。
     */
    fun withSessionEnv(
        invocation: String,
        sessionId: String? = com.mcp.ptc.currentSessionId(),
    ): String {
        val sid = sessionId?.trim()
        if (sid.isNullOrEmpty()) return invocation
        return SESSION_ENV_NAME + "=" + shellQuote(sid) + " " + invocation
    }

    /**
         * 构造工具脚本的执行调用：**cd 到插件根，再按路径执行脚本**，参数照旧按声明顺序作为位置参数。
         *
         * ## 为什么不再用 `python3 -c 脚本体` / `bash -s <<EOF`
         *
         * 那个写法有两个查很久才归因的坑，都会让插件作者写出「在我那儿好好的」代码：
         *
         *  1. **`__file__` / `__dirname` 不成立**。`-c` 模式下 python 的 `__file__` 是 None，
         *     `os.path.dirname(__file__)` 直接 NameError（真机复现：
         *     `NameError: name '__file__' is not defined`）。而插件定位自己的数据目录全靠它。
         *  2. **工作目录不是插件根**，是 PRoot 里的 `/`（实机 `pwd` 就是 `/`）。
         *     于是脚本里写 `data/state.json` 会落到 `/data/state.json` ——
         *     多个插件互相覆盖，卸载也不清理。
         *
         * 按路径执行 + 显式 cd 之后：`__file__` 是真实路径，`__dirname` 是 `scripts/`，
         * `os.getcwd()` 是插件根，node 的相对 `require()` 也按脚本所在目录解析。
         *
         * ## 参数契约
         *
         * `sys.argv[1:]` / `$1 $2` 的取值与旧写法**逐字相同**（旧的 `-c` 把脚本算 argv[0]，
         * 新的按路径执行也把脚本路径算 argv[0]，偏移一致）。
         * 唯一变的是 node：旧的 `node -e` 下 `process.argv = [exe, ...args]`，
         * 现在是 `[exe, script, ...args]` —— 插件里要写 `process.argv.slice(2)`。
         *
         * @param cwd 执行前 cd 进去的目录（工具通道传插件根）。空 = 不 cd。
         */
        fun buildScriptInvocation(
            interpreter: String,
            scriptPath: String,
            args: List<String>,
            cwd: String? = null,
        ): String {
            val launcher = when (interpreter) {
                "python3", "python" -> "python3"
                "node" -> "node"
                "sh" -> "sh"
                else -> "bash"
            }
            val shellArgs = args.joinToString(" ") { shellQuote(it) }
            val run = launcher + " " + shellQuote(scriptPath) + if (shellArgs.isEmpty()) "" else " " + shellArgs
            val dir = cwd?.trim()
            return if (dir.isNullOrEmpty()) run else "cd " + shellQuote(dir) + " && " + run
        }
    
    /** shell 单引号转义（安全拼接参数）。 */
    fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * 参数值 → 传给脚本的文本。
     *
     * 只能对标量用 `jsonPrimitive`：数组/对象调它会抛异常，早期实现把整段包在
     * runCatching 里，异常被吞成空串 —— 声明成 array / object 的参数**永远以 "" 传给脚本**，
     * 表现为「模型明明传了文件列表，脚本收到的却是空」。这里显式分支：标量取字面量，
     * 复合值取 JSON 文本（与 docs/plugin-system.md 的约定一致）。
     */
    internal fun argText(el: JsonElement?): String = when {
        el == null -> ""
        el is JsonPrimitive -> el.content
        else -> el.toString()
    }

    private fun errorJson(msg: String): String {
        val escaped = msg.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")
        return "{\"error\":\"" + escaped + "\"}"
    }
}

    /** 插件目录里的一种资源读取：filesDir 优先，assets 兜底（内置插件）。 */
    object PluginAssets {
    
        fun readText(context: Context, root: File, relative: String): String? {
            val f = File(root, relative)
            if (f.isFile) return runCatching { f.readText() }.getOrNull()
            return runCatching {
                context.assets.open(relative).use { s: InputStream -> s.bufferedReader().readText() }
            }.getOrNull()
        }
    }
    