package com.mcp.composition.plugin

import java.security.MessageDigest

/**
 * cordis.patch.yml 的解析结果 —— 纯逻辑，无 Android 依赖，可用 JVM 单测锁住契约。
 *
 * ## 为什么要解析这东西
 *
 * dsh 插件的分发包（bundle）由两半组成：
 *  - package.json 的 dsh.bundle.patch：指向这份 YAML；
 *  - 补丁文件本身：一行行 { id, name, config, disabled } 的插件条目。
 *
 * 我们对 dsh 插件「只能重写、不能搬」的判断针对的是**模块代码**（TS + ctx.* 运行时），
 * 那确实搬不动。但插件**要做什么**，绝大部分就写在这一行行清单里：装哪个模块、
 * 带什么配置、什么平台禁用。把这部分解析出来，「小修一下就能用」是成立的。
 *
 * ## 支持的 YAML 子集
 *
 * 只认插件清单实际用到的那点语法，**不是**通用 YAML 解析器：
 *  - 顶层节点列表：- insert: / - remove: / - replace:（另接受 - name: 直接跟条目的扁平写法）
 *  - 条目：- id: xxx 下的 name / disabled / config
 *  - 标量：裸字符串、单/双引号、true/false/null
 *  - # 注释与空行
 *  - !!js <expr> → 记为 [PluginEntry.script]，由 [evaluateJsish] 做安全求值
 *
 * 故意**不支持**锚点、多文档、折叠块 —— 遇到就按标量收着，不猜。
 */
object CordisPatch {

    /** 顶层操作：插入 / 移除 / 替换。 */
    enum class Op { INSERT, REMOVE, REPLACE }

    /**
     * patch 里的一行插件条目。
     *
     * @param id       条目 id（patch 用它定位、覆盖；同一棵树里应唯一）
     * @param name     模块包名（如 @deepseek-ai/dsh-experimental-auto-review）
     * @param config   扁平配置（键 → 标量字符串）；嵌套结构不展开，按原文保留
     * @param script   !!js 表达式原文（无则 null）
     * @param disabled 显式写了 disabled: true 时为 true
     * @param op       该条目所属的顶层操作
     * @param line     在 patch 文件中的起始行号（诊断用）
     */
    data class PluginEntry(
        val id: String,
        val name: String,
        val config: Map<String, String> = emptyMap(),
        val script: String? = null,
        val disabled: Boolean? = null,
        val op: Op = Op.INSERT,
        val line: Int = 0,
    ) {
        /** 模块短名：去掉 scope 与 dsh- / experimental- 前缀，用于生成稳定工具前缀。 */
        val shortName: String get() {
            val base = name.substringAfterLast('/')
            val trimmed = base.removePrefix("dsh-").removePrefix("experimental-")
            return trimmed.ifBlank { id }
        }

        /** 该条目在 Android 上是否应视为禁用。 */
        fun disabledOnAndroid(): Boolean = PluginEntryClassify.disabledOnAndroid(this)
    }

    /** 解析结果。 */
    data class Parsed(
        val entries: List<PluginEntry>,
        /** 非致命问题（未知语法被忽略、缺 name 的行等），用于在插件详情页提示。 */
        val warnings: List<String> = emptyList(),
    )

    /**
     * 解析 patch 文本。**永不抛异常**：畸形输入退化成「尽量抽出条目 + 记一条 warning」，
     * 因为这份文本来自第三方包，不能让它把整个插件加载流程带崩。
     */
    fun parse(text: String): Parsed {
        val entries = mutableListOf<PluginEntry>()
        val warnings = mutableListOf<String>()

        var currentOp: Op = Op.INSERT
        var seenTopLevelOp = false

        // 正在收集的条目
        var collecting = false
        var fields: MutableMap<String, String> = LinkedHashMap()
        var configFields: MutableMap<String, String> = LinkedHashMap()
        var scriptFields: MutableMap<String, String> = LinkedHashMap()
        var inConfig = false
        var startLine = 0

        fun flush() {
            if (!collecting) return
            collecting = false
            val id = unquote(fields["id"])
            val name = unquote(fields["name"])
            if (id.isBlank() && name.isBlank()) {
                warnings.add("第 " + startLine + " 行：缺 id 与 name，已忽略")
                return
            }
            val disabledRaw = fields["disabled"]?.trim()
            entries.add(
                PluginEntry(
                    id = id.ifBlank { name.substringAfterLast('/') },
                    name = name,
                    config = LinkedHashMap(configFields),
                    script = scriptFields["disabled"],
                    disabled = when {
                        disabledRaw == null -> null
                        disabledRaw.equals("true", true) -> true
                        disabledRaw.equals("false", true) -> false
                        else -> null
                    },
                    op = currentOp,
                    line = startLine,
                )
            )
        }

        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        for ((index, rawLine) in normalized.split('\n').withIndex()) {
            val lineNo = index + 1
            val noComment = stripComment(rawLine)
            if (noComment.isBlank()) continue
            val indent = noComment.length - noComment.trimStart().length
            val t = noComment.trim()

            // 顶层操作：缩进 0 的 "- xxx:" 或 "xxx:" 形式
            if (indent == 0) {
                val body = if (t.startsWith("-")) t.substring(1).trim() else t
                val headKey = body.substringBefore(':', "").trim().lowercase()
                val op = when (headKey) {
                    "insert" -> Op.INSERT
                    "remove" -> Op.REMOVE
                    "replace" -> Op.REPLACE
                    else -> null
                }
                if (op != null && body.contains(':')) {
                    flush()
                    currentOp = op
                    seenTopLevelOp = true
                    configFields = LinkedHashMap()
                    scriptFields = LinkedHashMap()
                    inConfig = false
                    continue
                }
                if (t.startsWith("-")) {
                    // 扁平写法 "- id: xxx"：当作当前 op 下的新条目
                    flush()
                    collecting = true
                    fields = LinkedHashMap()
                    configFields = LinkedHashMap()
                    scriptFields = LinkedHashMap()
                    inConfig = false
                    startLine = lineNo
                    readField(body, fields)
                    continue
                }
                // 空列表字面量 `[]`：dsh 里表示「本插件不注册任何模块」，是合法且最常见的写法
                // （只有工具/面板的插件都用它）。以前它会被当成「顶层不是列表项」报警告，
                // 用户在插件详情页看到一条莫名其妙的黄字，以为插件坏了。
                if (t.replace(" ", "") == "[]") continue
                warnings.add("第 " + lineNo + " 行：顶层不是列表项，已忽略")
                continue
            }

            if (!seenTopLevelOp && !collecting) {
                warnings.add("第 " + lineNo + " 行：缺少 insert/remove/replace 顶层节点，已忽略")
                continue
            }

            if (t.startsWith("-")) {
                // 新条目开始
                flush()
                collecting = true
                fields = LinkedHashMap()
                configFields = LinkedHashMap()
                scriptFields = LinkedHashMap()
                inConfig = false
                startLine = lineNo
                readField(t.substring(1).trim(), fields)
                continue
            }

            if (!collecting) continue

            val key = t.substringBefore(':', "").trim()
            val after = t.substringAfter(':', "").trim()
            when {
                key == "config" && after.isEmpty() -> inConfig = true
                inConfig -> configFields[key] = unquote(after)
                // 注意要连 key 一起判断：真实写法是 `disabled: !!js process.platform === 'android'`，
                // 值在 `:` 之后，但也存在 `!!js` 出现在 key 一侧的变形，两边检查更稳。
                after.startsWith("!!js") || t.startsWith("!!js") -> {
                    val expr = unquote(after.removePrefix("!!js").trim())
                    scriptFields[key] = expr
                    fields[key] = after
                }
                else -> fields[key] = after
            }
        }
        flush()

        return Parsed(entries, warnings)
    }

    private fun readField(text: String, into: MutableMap<String, String>) {
        if (text.isEmpty()) return
        val key = text.substringBefore(':', "").trim()
        if (key.isEmpty()) return
        into[key] = text.substringAfter(':', "").trim()
    }

    /** 去掉引号。只处理首尾成对的单/双引号，不做转义展开。 */
    internal fun unquote(value: String?): String {
        val v = value?.trim() ?: return ""
        if (v.length >= 2) {
            val first = v.first()
            val last = v.last()
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return v.substring(1, v.length - 1)
            }
        }
        return v
    }

    /**
     * 去掉行尾注释。**只处理不在引号里的 #**：模块名、配置值都可能含 #。
     */
    internal fun stripComment(line: String): String {
        var quote: Char = 0.toChar()
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (quote != 0.toChar()) {
                if (c == quote) quote = 0.toChar()
            } else if (c == '"' || c == '\'') {
                quote = c
            } else if (c == '#' && (i == 0 || line[i - 1].isWhitespace())) {
                return line.substring(0, i)
            }
            i++
        }
        return line
    }

    // ─────────────────────────── !!js 求值 ───────────────────────────

    /**
     * !!js 表达式的**安全子集求值**。
     *
     * patch 里 !!js 的用途高度集中，实际出现的都是平台判定或路径拼接，例如：
     *   disabled: !!js process.platform !== 'darwin'
     *   root: !!js dshHomePath('sessions')
     *   disabled: !!js !ctx.get('profileContext')
     *
     * 我们不执行 JS（那等于在手机里跑第三方代码），只识别白名单形态，
     * 其余一律求值为 null（= 未知），由调用方按「禁用」处理 —— **未知不放大权限**。
     */
    fun evaluateJsish(expr: String?): Any? {
        val e = expr?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (e.equals("true", true)) return true
        if (e.equals("false", true)) return false

        // 平台判定：只认 `process.platform {op} 'value'` 这一种形态。
        val platform = PlatformEval.match(e)
        if (platform != null) return platform

        // `!ctx.get('x')` = 该服务存在时禁用：在独立宿主里没有对应服务，一律视为「已禁用」。
        if (e.startsWith("!") && e.contains("ctx.get(")) return true

        val homeRe = Regex("""^dshHomePath\(([^)]*)\)$""")
        val hm = homeRe.find(e)
        if (hm != null) {
            val args = hm.groupValues[1].split(',')
                .map { unquote(it) }
                .filter { it.isNotEmpty() }
            return if (args.isEmpty()) null else args.joinToString("/")
        }
        return null
    }

    const val ANDROID_PLATFORM = "android"

    /** 文本指纹（用于「patch 内容变了就重新解析」的缓存判定）。 */
    fun fingerprint(text: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(text.toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { b -> String.format("%02x", b) }
    }
}

/**
 * 条目分类：判断一个 dsh 插件条目在 Android 宿主上「能不能跑、大概要什么」。
 *
 * 这是「小修就能用」的核心判断逻辑。它**不执行**任何插件代码，只看模块名与配置，
 * 按命名约定给出可移植性判断 —— 命名约定在 dsh 生态里非常稳定
 * （见 docs/cookbook/adding-a-package.zh.md 的角色命名表：tool- / skill- / client-ui- / mcp- …）。
 */
object PluginEntryClassify {

    /** 可移植性档位。 */
    enum class Portability(val zh: String) {
        /** 纯 MCP 服务声明：可以直接连。 */
        MCP("MCP 服务（可直接连接）"),
        /** 带 skill 目录 / 脚本：能力可复用。 */
        SKILL("技能包（能力可移植）"),
        /** 工具模块：需要按其 README/源码补一份能力声明。 */
        TOOL("工具模块（需小修移植）"),
        /** 浏览器半（client UI）：无对应渲染入口。 */
        CLIENT_UI("界面组件（仅桌面）"),
        /** 改写宿主行为的模块。 */
        HOST_MODIFICATION("宿主改写（仅桌面）"),
        /** 组装层，不是功能插件。 */
        INFRA("组装层（不是功能插件）"),
        UNKNOWN("未分类"),
    }

    private val CLIENT_MARKERS = listOf("client-ui", "ui-", "-ui", "web-client", "client/")
    private val INFRA_MARKERS = listOf("bundle", "preset", "hmr", "plugin-market")
    private val HOST_MARKERS = listOf(
        "session", "persistence", "sandbox", "subagent", "storage", "compaction", "telemetry",
        "provider-registry", "agent-loop", "system-prompt", "token-meter",
    )

    /** 判定可移植性。优先级：MCP > CLIENT_UI > INFRA > SKILL > TOOL > HOST_MODIFICATION。 */
    fun portabilityOf(entry: CordisPatch.PluginEntry): Portability {
        val n = entry.name.lowercase()
        val short = entry.id.lowercase()
        if (short.contains("mcp") || n.endsWith("-mcp") || n.contains("mcp-server")) return Portability.MCP
        // ⚠️ 必须检查**完整包名**而不是短名：短名会剥掉 "client-ui-" 前缀（见 PluginEntry.shortName），
        // 只查短名会让 dsh-experimental-client-ui-voice-input 漏判成工具模块。
        if (CLIENT_MARKERS.any { n.contains(it) }) {
            return Portability.CLIENT_UI
        }
        if (INFRA_MARKERS.any { n.contains(it) || short.contains(it) }) return Portability.INFRA
        if (n.contains("skill") || short.contains("skill")) return Portability.SKILL
        // 真实的工具模块名多为 `dsh-experimental-auto-review` / `dsh-tool-terminal`：
        // 既认 tool-/\-tool 的显式命名，也认 experimental- 前缀（dsh 用这个前缀放实验性能力模块）。
        if (n.contains("tool-") || n.endsWith("-tool") || short.startsWith("tool-") ||
            n.contains("experimental-") || short.startsWith("experimental-")
        ) return Portability.TOOL
        // 宿主改写类排在最后：它命中面最宽（session / storage / sandbox 这些词太常见），
        // 放前面会把 auto-review 之类的功能模块一起吞掉。
        if (HOST_MARKERS.any { n.contains(it) || short.contains(it) }) return Portability.HOST_MODIFICATION
        return Portability.UNKNOWN
    }

    /** 该条目在 Android 上是否应视为禁用（读 disabled 或 !!js 平台判定）。 */
    fun disabledOnAndroid(entry: CordisPatch.PluginEntry): Boolean {
        if (entry.disabled == true) return true
        val script = entry.script ?: return false
        val v = CordisPatch.evaluateJsish(script)
        return if (v is Boolean) v else true // 未知表达式 → 按禁用处理（不猜）
    }

    /**
     * 生成候选工具名前缀：模块短名，只保留 [A-Za-z0-9_]，小写，首字符非数字。
     */
    fun toolPrefix(entry: CordisPatch.PluginEntry): String {
        val raw = entry.shortName.ifBlank { entry.id }
        val sanitized = raw.replace(Regex("[^A-Za-z0-9_]"), "_").lowercase()
        if (sanitized.isEmpty()) return "plugin"
        return if (sanitized[0].isDigit()) "p_" + sanitized else sanitized
    }
}

    /**
     * 平台判定的独立求值器。
     *
     * 单独抽成一个对象而不是内联在 [CordisPatch.evaluateJsish] 里，是为了让这段逻辑可以
     * 独立单测（它处理的是第三方包里的表达式文本，边界情况多）。
     */
    internal object PlatformEval {

        /** 本宿主的 process.platform 等价取值。 */
        private const val ANDROID = "android"


        /** 识别 `process.platform {op} 'value'`，命中时返回布尔结果，否则 null。 */
        fun match(expr: String): Boolean? {
            val text = expr.trim()
            if (text.indexOf("process.platform") < 0) return null
            val quote = text.lastIndexOf('\'')
            if (quote <= 2) return null
            val open = text.lastIndexOf('\'', quote - 1)
            if (open < 0) return null
            val target = text.substring(open + 1, quote)
            if (target.isEmpty()) return null
            val needNegate = text.indexOf("!==") >= 0
            val sameAsHost = target.equals(ANDROID, true)
            if (needNegate) {
                return true
            }
            return sameAsHost
        }
    }
