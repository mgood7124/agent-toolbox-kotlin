package com.mcp.composition.plugin

import com.mcp.serialization.McpJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 插件清单（plugin.json / package.json）—— 我们从 dsh 分发包**换取**来的那部分。
 *
 * ## 关系
 *
 * dsh 分发包 = package.json（dsh.bundle.patch 字段）+ cordis.patch.yml + TS 模块代码。
 * 前两者是**可读的意图**（装什么、带什么配置），最后一项是**不可执行的实现**。
 * 因此 [DshBundle.fromJsonText] 只把可读部分读出来：
 *
 * ```
 * 第三方 dsh 插件目录
 *   package.json          -> name / version / description / license / dsh.bundle.patch
 *   cordis.patch.yml      -> 每行一个模块（id / name / config / disabled）
 *   plugins/ 目录下       -> 每个模块的「能力声明」（我们扩展的补充文件）
 *   skills/<name>/        -> 原样的 skill 目录，直接复用现有 SkillDefinition
 *   mcp.json              -> 可直接连接的 MCP 服务器
 * ```
 *
 * 其中 plugins 目录下的 JSON 是**我们独有的一层**：dsh 模块的能力写死在 TS 里，我们读不了，
 * 那就让插件包额外声明「这个模块提供哪些能力、怎么执行」。把这块空白补上，插件就真的能跑，
 * 这就是「小修一下」里「小修」具体落的位置。
 */
data class DshBundle(
    /** 包名，如 @deepseek-ai/dsh-experimental-auto-review；缺失时退回目录名。 */
    val packageName: String,
    val version: String = "",
    val description: String = "",
    val license: String = "",
    /** package.json 的 dsh.bundle.patch 指向的文件名（相对包目录）。 */
    val patchFile: String = "",
    /** 插件来源描述（github url / 本地目录）。 */
    val source: String = "",
    /** patch 解析结果。失败时为空 + issues 里记原因。 */
    val patch: CordisPatch.Parsed = CordisPatch.Parsed(emptyList()),
    /** 补充的能力声明，键为模块 id 或模块包名。 */
    val capabilities: Map<String, PluginCapability> = emptyMap(),
    /** 目录里发现的原样 skill 目录名。 */
    val skillDirs: List<String> = emptyList(),
    /** 目录里 mcp.json 声明的服务器。 */
    val mcpServers: List<PluginMcpServer> = emptyList(),
    /** 已知信息不足或格式问题；展示在插件详情页，不阻断加载。 */
    val issues: List<String> = emptyList(),
) {
    /** 稳定的插件 id：优先包名，否则目录名。 */
    val id: String get() = packageName

    /** 汇总：所有条目的可移植性判断，用于详情页与工具注册门控。 */
    fun entryViews(): List<PluginEntryView> = patch.entries.map { e ->
        val port = PluginEntryClassify.portabilityOf(e)
        val cap = capabilities[e.id] ?: capabilities[e.name]
        PluginEntryView(
            id = e.id,
            name = e.name,
            portability = port,
            disabled = e.disabledOnAndroid(),
            capabilityCount = cap?.tools?.size ?: 0,
            configKeys = e.config.keys.toList(),
        )
    }

    companion object {
        /** 每个插件最多读多少个能力声明文件（防御畸形包）。 */
        private const val MAX_CAPABILITY_FILES = 64

        /** 从 package.json 文本解析基础信息（不碰文件系统，便于单测）。 */
        fun fromJsonText(json: String, fallbackName: String = ""): DshBundle? {
            val obj = runCatching { McpJson.parseToJsonElement(json).jsonObject }.getOrNull() ?: return null
            val name = obj.str("name") ?: fallbackName
            if (name.isBlank()) return null
            val patchElem = runCatching {
                obj["dsh"]?.jsonObject?.get("bundle")?.jsonObject?.get("patch")
            }.getOrNull()
            val patchFile = when (patchElem) {
                is JsonPrimitive -> patchElem.contentOrNull ?: ""
                is JsonArray -> (patchElem.firstOrNull() as? JsonPrimitive)?.contentOrNull ?: ""
                else -> ""
            }
            val repo = runCatching { obj["repository"]?.jsonObject?.str("url") }.getOrNull() ?: ""
            return DshBundle(
                packageName = name,
                version = obj.str("version") ?: "",
                description = obj.str("description") ?: "",
                license = obj.str("license") ?: "",
                patchFile = patchFile,
                source = repo,
            )
        }

        /** 把已解析的 manifest 与 patch 文本、补充声明合并成完整 bundle。 */
        fun merge(
            manifest: DshBundle,
            patchText: String?,
            capabilityTexts: Map<String, String>,
            skillDirs: List<String>,
            mcpServers: List<PluginMcpServer>,
        ): DshBundle {
            val issues = mutableListOf<String>()
            val patch = if (patchText.isNullOrBlank()) {
                val target = manifest.patchFile.ifBlank { "(空)" }
                issues.add("未找到 patch 文件（package.json 的 dsh.bundle.patch 指向 " + target + "）")
                CordisPatch.Parsed(emptyList())
            } else {
                CordisPatch.parse(patchText).also { parsed -> parsed.warnings.forEach { issues.add(it) } }
            }
            if (manifest.license.isBlank()) {
                issues.add("包未声明 license：对外分发前必须先确认许可证（无 LICENSE 视为保留所有权利）")
            }
            val caps = LinkedHashMap<String, PluginCapability>()
            var read = 0
            for (fileName in capabilityTexts.keys) {
                if (read >= MAX_CAPABILITY_FILES) {
                    issues.add("能力声明文件超过 " + MAX_CAPABILITY_FILES + " 个，其余已忽略")
                    break
                }
                read++
                val cap = PluginCapability.fromJsonText(capabilityTexts[fileName] ?: "")
                if (cap == null) {
                    issues.add("能力声明 " + fileName + " 解析失败，已忽略")
                    continue
                }
                val key = cap.targetId.ifBlank { cap.targetName.ifBlank { fileName } }
                caps[key] = cap
            }
            val pending = patch.entries.filter { e ->
                caps[e.id] == null && caps[e.name] == null &&
                    PluginEntryClassify.portabilityOf(e) == PluginEntryClassify.Portability.TOOL
            }
            if (pending.isNotEmpty()) {
                issues.add("" + pending.size + " 个工具模块缺少能力声明，当前不会注册工具（需要补 plugins/<模块id>.json）")
            }
            return manifest.copy(
                patch = patch,
                capabilities = caps,
                skillDirs = skillDirs,
                mcpServers = mcpServers,
                issues = issues,
            )
        }

        internal fun JsonObject.str(key: String): String? =
            runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()
    }
}

/** 详情页展示用的条目视图（[DshBundle] 的派生数据，不含解析细节）。 */
data class PluginEntryView(
    val id: String,
    val name: String,
    val portability: PluginEntryClassify.Portability,
    val disabled: Boolean,
    val capabilityCount: Int,
    val configKeys: List<String>,
)

/**
 * 一个 dsh 模块的**能力声明** —— 我们补的那块空白。
 *
 * 字段与真实的 ctx.tools.register(defineTool(...)) 一一对应。parameters 的写法与 dsh 的
 * ParameterSchemaSpec 完全一致（type / required / description / enum），从 TS 源码里抄是逐字搬运。
 *
 *     { "target": { "id": "auto-review" },
 *       "tools": [ { "name": "review_diff",
 *                    "parameters": { "diff": { "type": "string", "required": true } },
 *                    "impl": { "kind": "script", "entry": "scripts/review.sh" } } ] }
 */
data class PluginCapability(
    val targetId: String = "",
    val targetName: String = "",
    val tools: List<PluginToolSpec> = emptyList(),
    /** 系统能力后端声明。解析失败只丢单项，不牵连 tools/hooks/ui。 */
    val provides: List<PluginProvideSpec> = emptyList(),
    /** 工具调用钩子（见 docs/plugin-system.md §2.5）；缺省即这个插件不干预任何已有工具。 */
    val hooks: List<PluginHookSpec> = emptyList(),
    /** UI 面板声明（见 docs/plugin-ui-extension.md）；缺省即这个插件不贡献界面。 */
    val ui: List<PluginUiSpec> = emptyList(),
    /**
     * 插件自带的**使用说明**（可选），会原样注入系统提示词的「已启用的插件」段。
     *
     * 为什么需要它：工具 description 只有一行，写不下跨工具约定（「所有工具都要先跑
     * preflight」「计分口径别自己改」「工件目录在哪」）。这类内容在上游 dsh 生态里写在
     * ctx.system-prompt 补丁里；我们收窄成**纯文本声明**：只影响提示词文本，不动宿主行为。
     *
     * 边界（有意为之，别放宽）：
     *  - 只读文本、不执行代码，不能改宿主的审批/权限/工具面判定；
     *  - 受 PLUGIN 分块开关与「插件已启用」双重门控，禁用即消失；
     *  - 长度上限 [MAX_PROMPT_CHARS]，超出截断（截断本身在插件详情里可见）。
     */
    val prompt: String = "",
    /** 独立提示词段，与旧 prompt 聚合说明并存。 */
    val promptSections: List<PluginPromptSectionSpec> = emptyList(),
    /**
     * 插件自带的**预设 id 列表**（`presets[]`）。
     *
     * 这里**只存 id**，预设本体放在插件目录的 `presets/<id>.json`（与 assets/presets 同一格式，
     * 直接复用 [com.mcp.preset.Preset] 的反序列化）。这么定的理由：预设字段有十来个（系统提示词
     * 覆盖、工具白名单、协议风格……），若在能力声明里再定义一遍，等于把 Preset 的 schema
     * 抄第二次，两份迟早漂移；而插件作者本来就要写那个 JSON 文件。
     *
     * 纪律：id 必须带 `plugin.` 前缀（见 [com.mcp.preset.PresetManager.PLUGIN_PREFIX]），
     * 否则跳过并记一条 issue —— 预设能改系统提示词与工具面，不能允许插件抢占内建命名空间。
     */
    val presets: List<String> = emptyList(),
) {
    companion object {
        /**
         * 单个插件说明的字数上限。
         *
         * 定 4000 的理由：这段进的是逐字节稳定的系统提示词前缀，越长每轮多花的 token 越多、
         * 也越容易把缓存前缀撑断。真实使用里一段「使用约定」几百字就够；4000 已相当宽松，
         * 再长多半是把整份文档塞进来了 —— 那该写成技能（skill），不是提示词。
         */
        const val MAX_PROMPT_CHARS = 4000

        fun fromJsonText(text: String): PluginCapability? {
            val obj = runCatching { McpJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
            val target = runCatching { obj["target"]?.jsonObject }.getOrNull()
            val toolsRaw = runCatching { obj["tools"] as? JsonArray }.getOrNull() ?: emptyList()
            val tools = mutableListOf<PluginToolSpec>()
            for (el in toolsRaw) {
                val t = runCatching { el.jsonObject }.getOrNull() ?: continue
                val toolName = runCatching { t["name"]?.jsonPrimitive?.contentOrNull }.getOrNull() ?: continue
                tools.add(
                    PluginToolSpec(
                        name = toolName,
                        description = runCatching { t["description"]?.jsonPrimitive?.contentOrNull }.getOrNull() ?: "",
                        rawParameters = t["parameters"],
                        impl = runCatching { t["impl"]?.jsonObject }.getOrNull(),
                    )
                )
            }
            val providesRaw = runCatching { obj["provides"] as? JsonArray }.getOrNull() ?: emptyList()
            val provides = mutableListOf<PluginProvideSpec>()
            for (el in providesRaw) {
                val p = runCatching { el.jsonObject }.getOrNull() ?: continue
                val key = runCatching { p["key"]?.jsonPrimitive?.contentOrNull }.getOrNull()?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: continue
                val impl = runCatching { p["impl"]?.jsonObject }.getOrNull() ?: continue
                provides.add(PluginProvideSpec(key, impl))
            }
            // hooks 段是可选增强：解析失败只丢掉钩子，不要让整份能力声明作废。
            val hooksRaw = runCatching { obj["hooks"] as? JsonArray }.getOrNull() ?: emptyList()
            val hooks = mutableListOf<PluginHookSpec>()
            for (el in hooksRaw) {
                val h = runCatching { el.jsonObject }.getOrNull() ?: continue
                val stage = runCatching { h["stage"]?.jsonPrimitive?.contentOrNull }.getOrNull() ?: "beforeCall"
                // 只认 before_call / beforeCall；别的 stage 静默忽略（未来扩展位，不是错误）。
                if (stage != "before_call" && stage != "beforeCall") continue
                val targets = mutableListOf<String>()
                runCatching { h["tools"] as? JsonArray }.getOrNull()?.forEach { itEl ->
                    runCatching { itEl.jsonPrimitive.contentOrNull }.getOrNull()?.trim()
                        ?.takeIf { it.isNotEmpty() }?.let { targets.add(it) }
                }
                if (targets.isEmpty()) continue
                hooks.add(
                    PluginHookSpec(
                        stage = stage,
                        tools = targets,
                        impl = runCatching { h["impl"]?.jsonObject }.getOrNull(),
                    )
                )
            }
            // ui 段同样是可选增强：解析失败只丢这块面板，不影响工具与钩子。
            val uiRaw = runCatching { obj["ui"] as? JsonArray }.getOrNull() ?: emptyList()
            val ui = mutableListOf<PluginUiSpec>()
            for (el in uiRaw) {
                val u = runCatching { el.jsonObject }.getOrNull() ?: continue
                val panelId = runCatching { u["id"]?.jsonPrimitive?.contentOrNull }.getOrNull()?.trim()
                if (panelId.isNullOrBlank()) continue
                val slot = runCatching { u["slot"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: PluginUiSpec.DEFAULT_SLOT
                // 插槽不再白名单过滤：宿主认识 composer_dock（输入区胶囊）与 page（自定义页面），
                // 其它取值也不丢面板，由前端落到自定义页面里按 slot 标注显示 —— 新增插槽不必再改解析层。
                val refresh = runCatching { u["refreshMs"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() }.getOrNull()
                ui.add(
                    PluginUiSpec(
                        id = panelId,
                        title = runCatching { u["title"]?.jsonPrimitive?.contentOrNull }.getOrNull() ?: "",
                        slot = slot,
                        refreshMs = refresh ?: 0L,
                        impl = runCatching { u["impl"]?.jsonObject }.getOrNull(),
                    )
                )
            }
            // prompt 段：接受字符串，也接受 {"text": "..."} 这种带元信息的写法
            //（与 dsh 的 system-prompt 补丁同形，移植时不用改结构）。解析失败只丢它，
            // 不影响工具 / 钩子 / 面板。
            val promptRaw = runCatching {
                when (val el = obj["prompt"]) {
                    null -> ""
                    is JsonPrimitive -> el.contentOrNull.orEmpty()
                    else -> el.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                }
            }.getOrNull().orEmpty().trim()
            val prompt = if (promptRaw.length > MAX_PROMPT_CHARS) promptRaw.take(MAX_PROMPT_CHARS) else promptRaw
            val promptSections = mutableListOf<PluginPromptSectionSpec>()
            val sectionsRaw = runCatching { obj["promptSections"] as? JsonArray }.getOrNull() ?: emptyList()
            for (el in sectionsRaw) {
                val section = runCatching { el.jsonObject }.getOrNull() ?: continue
                val id = runCatching { section["id"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                promptSections.add(
                    PluginPromptSectionSpec(
                        id = id,
                        order = runCatching { section["order"]?.jsonPrimitive?.contentOrNull?.toInt() }.getOrNull() ?: 50,
                        stable = runCatching { section["stable"]?.jsonPrimitive?.contentOrNull?.toBooleanStrict() }.getOrNull() ?: true,
                        title = runCatching { section["title"]?.jsonPrimitive?.contentOrNull }.getOrNull() ?: id,
                        text = runCatching { section["text"]?.jsonPrimitive?.contentOrNull }.getOrNull() ?: "",
                    )
                )
            }
            // presets 段：只收 id 字符串（预设本体在插件目录 presets/<id>.json）。
            // 非字符串项跳过而不是整段作废：一个写错的项不该让其余预设一起消失。
            val presets = mutableListOf<String>()
            val presetsRaw = runCatching { obj["presets"] as? JsonArray }.getOrNull() ?: emptyList()
            for (el in presetsRaw) {
                // 只收字符串：数字 / 对象项跳过（contentOrNull 会把 42 读成 "42"，那是个假 id）。
                val prim = el as? JsonPrimitive ?: continue
                if (!prim.isString) continue
                val pid = prim.content.trim().takeIf { it.isNotEmpty() } ?: continue
                presets.add(pid)
            }
            return PluginCapability(
                targetId = runCatching { target?.get("id")?.jsonPrimitive?.contentOrNull }.getOrNull() ?: "",
                targetName = runCatching { target?.get("name")?.jsonPrimitive?.contentOrNull }.getOrNull() ?: "",
                tools = tools,
                provides = provides,
                hooks = hooks,
                ui = ui,
                prompt = prompt,
                promptSections = promptSections,
                presets = presets,
            )
        }
    }
}

data class PluginPromptSectionSpec(
        val id: String,
        val order: Int = 50,
        val stable: Boolean = true,
        val title: String = "",
        val text: String = "",
    )

    /** 一个系统能力提供项。当前仅支持 impl.kind=script，注册时再按白名单裁决。 */
data class PluginProvideSpec(
    val key: String,
    val impl: JsonObject,
) {
    fun scriptImpl(): PluginImpl.Script? =
        PluginImpl.fromJson(impl, emptyMap()) as? PluginImpl.Script
}

/** 能力声明里的一个工具。 */
data class PluginToolSpec(
    val name: String,
    val description: String = "",
    /** 原样保留 dsh 风格的参数 schema，注册时再转成 ParamSpec。 */
    val rawParameters: JsonElement? = null,
    /** 执行方式声明（见 PluginExecutor）。 */
    val impl: JsonObject? = null,
)



/**
 * 能力声明里的一个 UI 面板（`ui[]`），协议见 docs/plugin-ui-extension.md。
 *
 * 插件只声明「要一块面板 + 数据从哪来」，具体长什么样由宿主渲染器决定；
 * 组件子集是固定 7 种，插件无法自定义样式或绝对定位。
 */
data class PluginUiSpec(
    val id: String,
    val title: String = "",
    /**
     * 想放在哪。宿主目前有两处渲染入口：composer_dock（聊天页输入框上方胶囊）与
     * page（自定义页面「插件面板」）。写别的值不报错也不算错：面板照旧可取数，
     * 由自定义页面标出来源显示。
     */
    val slot: String = DEFAULT_SLOT,
    /** 宿主轮询间隔（毫秒）；0 = 只在展开时拉一次。渲染层会再夹下限。 */
    val refreshMs: Long = 0L,
    /** 取数方式，与工具/钩子共用 script / mcp / static。 */
    val impl: JsonObject?,
) {
    companion object {
        /** 历史默认插槽（跨插件稳定的字符串值，不能写成别的常量引用）。 */
        const val DEFAULT_SLOT = "composer_dock"

        /** 聊天页输入区浮层（历史默认值）。 */
        const val SLOT_COMPOSER_DOCK = "composer_dock"

        /** 自定义页面：面板平铺进「插件面板」页，适合体检、看板这类一整屏的信息。 */
        const val SLOT_PAGE = "page"

        /** 页面入口里能用的插槽取值（前端据此决定是否平铺）。 */
        fun isPageSlot(slot: String): Boolean = slot == SLOT_PAGE || slot == "custom_page"

        /** 轮询下限：太快轮询等于常驻耗电，折叠态本来也不拉。 */
        const val MIN_REFRESH_MS = 5_000L
    }
}
/**
 * 能力声明里的一个工具调用钩子（`hooks[]`）。
 *
 * 只支持 `before_call`：工具执行前介入。没有 post 钩子是有意的 ——
 * 结果改写等于允许插件伪造任何工具输出，见 docs/plugin-system.md §2.5。
 */
data class PluginHookSpec(
    val stage: String,
    /** 关注哪些工具；包含 `*` 表示全部。 */
    val tools: List<String>,
    /** 执行方式声明，与工具共用 PluginExecutor 的 script / mcp / static 三种。 */
    val impl: JsonObject?,
) {
    /** 是否关注某个具体工具名。 */
    fun matches(toolName: String): Boolean = tools.any { it == "*" || it == toolName }
}
/** mcp.json 里声明的 MCP 服务器。字段与 dsh 的 MCP 配置一致：url / headers / token。 */
data class PluginMcpServer(
    val id: String,
    val url: String,
    val token: String = "",
    val trustSelfSigned: Boolean = false,
    val label: String = "",
    val tools: List<String> = emptyList(),
)
