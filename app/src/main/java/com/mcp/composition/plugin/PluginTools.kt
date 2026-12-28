package com.mcp.composition.plugin

import android.content.Context
import com.mcp.LogStore
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * 插件管理工具（`plugin_*`）：让模型自己读写插件包。
 *
 * ## 为什么这些工具必须存在
 *
 * 「模型把 dsh 插件改成自己的」这条流水线里，模型至少要做两件事：
 *  1. **看**：这个插件有哪些模块、哪些能移植、缺了哪些能力声明；
 *  2. **写**：把缺的能力声明补上（plugins/&lt;模块id&gt;.json），然后让宿主重扫。
 *
 * 少了 1，模型只能猜；少了 2，模型只能让用户手动往手机里拷文件。所以这三个工具
 * 是流水线的**最小闭环**，不是可选的便利功能。
 *
 * ⚠️ 安全边界（写死在实现里，不靠提示词约束）：
 *  - 只能写 `plugins/`、`scripts/`、`skills/` 三个子目录，且必须是插件目录内的普通文件；
 *  - 路径里出现 `..` 一律拒绝（避免顺着相对路径写出插件目录）；
 *  - **内置插件不可写**（它是 APK 的一部分，改了下次启动就被覆盖，只会让用户以为改坏了）；
 *  - 不提供「删除插件目录」「启用插件」——两条都只能由真人在插件页操作。
 *    模型能写插件内容，但不能给自己授权，这是本文件里唯一一条不可协商的边界。
 */
object PluginTools {

    /** 允许写入的子目录白名单。skills/ 用于让模型补一个插件附带技能。 */
    private val WRITABLE_SUBDIRS = listOf("plugins", "scripts", "skills")

    fun tools(context: Context): List<ToolDef> =
        listOf(listPlugins(context), inspectPlugin(context), writePluginFile(context), reloadPlugins(context))

    // ─────────────────────── reload_plugins ───────────────────────

    private fun reloadPlugins(context: Context): ToolDef = tool("reload_plugins") {
        description = "重新扫描插件目录并注册工具（写完能力声明后调用）。" +
            "会注销全部插件工具再重新加载，失败原因记在 list_plugins 的输出里。"

        handler { _ ->
            val rt = runCatching { com.mcp.composition.ToolRuntimeHolder.current() }.getOrNull()
                ?: return@handler "插件运行时尚未初始化。"
            runCatching { rt.rescanPlugins() }.getOrElse { e ->
                return@handler "重扫失败：" + (e.message ?: e.javaClass.simpleName)
            }
            val plugins = rt.pluginManager.allPlugins()
            val toolCount = plugins.sumOf { rt.pluginRegistry.toolCountFor(it.id) }
            "重扫完成：" + plugins.size + " 个插件，" + toolCount + " 个插件工具已注册。细节用 list_plugins 查看。"
        }
    }

    // ───────────────────────── list_plugins ─────────────────────────

    private fun listPlugins(context: Context): ToolDef = tool("list_plugins") {
        description = "列出已安装的插件及其模块分类（MCP / 技能 / 工具 / 界面 / 宿主改写），" +
            "并标明每个插件是否已由用户启用。用于判断某个 dsh 插件能不能在手机上跑、缺什么。只读。"
        handler { _ ->
            val rt = runCatching { com.mcp.composition.ToolRuntimeHolder.current() }.getOrNull()
                ?: return@handler "插件运行时尚未初始化。"
            val plugins = rt.pluginManager.allPlugins()
            if (plugins.isEmpty()) {
                return@handler "当前没有已安装的插件。插件目录：" +
                    File(context.filesDir, "plugins").absolutePath
            }
            buildString {
                appendLine("已安装插件 " + plugins.size + " 个（目录 " + File(context.filesDir, "plugins").absolutePath + "）：")
                for (p in plugins) {
                    val n = rt.pluginRegistry.toolCountFor(p.id)
                    val enabled = rt.pluginManager.isEnabled(p.id)
                    appendLine()
                    appendLine("## " + p.id + (if (p.version.isNotBlank()) " v" + p.version else ""))
                    appendLine(
                        (if (enabled) "状态：已启用" else "状态：未启用（需用户在插件页确认后才注册工具）") +
                            "；来源：" + if (rt.pluginManager.isBuiltin(p.id)) "内置" else "用户导入"
                    )
                    if (p.description.isNotBlank()) appendLine(p.description)
                    appendLine("注册工具数：" + n + "；模块 " + p.patch.entries.size + " 个；能力声明 " + p.capabilities.size + " 份")
                    for (view in p.entryViews()) {
                        val tag = if (view.disabled) "[禁用]" else "[" + view.portability.zh + "]"
                        appendLine("  - " + view.id + "  " + tag + (if (view.capabilityCount > 0) "（已声明 " + view.capabilityCount + " 个工具）" else ""))
                    }
                    if (p.skillDirs.isNotEmpty()) appendLine("    附带技能：" + p.skillDirs.joinToString("、"))
                    // dsh 插件**代码里**注册的贡献：提示词段与事件订阅。
                    // 不显示的话，用户完全看不出「这个插件往提示词里加了东西」——
                    // 而提示词恰恰是最该让人看得见的一类副作用。
                    // 服务逐项对账：插件 inject 里的每个名字，本机到底接没接。
                    val svc = DshRuntime.servicesOf(p.id)
                    if (svc.isNotEmpty()) {
                        val real = svc.filter { it in DshRuntime.REAL_SERVICES }
                        val stub = svc.filterNot { it in DshRuntime.REAL_SERVICES }
                        appendLine("    依赖服务：已接 " + (if (real.isEmpty()) "无" else real.joinToString("、")))
                        if (stub.isNotEmpty()) {
                            appendLine("      桩（用到会失败）：" + stub.joinToString("、"))
                        }
                    }
                    val sections = DshRuntime.promptSectionsOf(p.id)
                    if (sections.isNotEmpty()) {
                        appendLine(" 　提示词段 " + sections.size + " 段：")
                        for (s in sections) {
                            appendLine("      " + s.name + "（order " + s.order + "，" + s.text.length + " 字）：" + s.text.take(80).replace("\n", " "))
                        }
                    }
                    val bindings = DshRuntime.eventsOf(p.id)
                    if (bindings.isNotEmpty()) {
                        appendLine(" 　事件订阅：")
                        for (e in bindings) {
                            // wired=false 要说清楚：订了也不会响，别让人以为在收事件。
                            appendLine("      " + e.name + "（" + e.handlers + " 个处理器）" + if (e.wired) "" else "  ← 本机无此阶段，不会触发")
                        }
                    }
                    rt.pluginRegistry.lastErrorFor(p.id)?.let { appendLine("  ! " + it) }
                    DshRuntime.contributionsOf(p.id).flatMap { it.hookErrors }.takeLast(3).forEach {
                        appendLine("  ! 钩子异常：" + it)
                    }
                }
            }
        }
    }

    // ──────────────────────── inspect_plugin ────────────────────────

    private fun inspectPlugin(context: Context): ToolDef = tool("inspect_plugin") {
        description = "查看某个插件的完整解析结果：模块清单、可移植性分类、能力声明缺口、语法问题。" +
            "移植第三方 dsh 插件前先用它看清「哪些能留、哪些要丢」。只读。"

        string("plugin_id") {
            description = "插件 id（即包名，如 @scope/dsh-plugin-foo；list_plugins 会给出）"
            required = true
        }

        handler { args ->
            val id = args["plugin_id"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (id.isEmpty()) return@handler "缺少 plugin_id。"
            val rt = runCatching { com.mcp.composition.ToolRuntimeHolder.current() }.getOrNull()
                ?: return@handler "插件运行时尚未初始化。"
            val bundle = rt.pluginManager.getPlugin(id)
                ?: return@handler "找不到插件 " + id + "。先调 list_plugins 看当前装了哪些。"
            buildString {
                appendLine("# " + bundle.id + "  v" + bundle.version)
                appendLine(
                    "来源：" + (if (rt.pluginManager.isBuiltin(id)) "APK 内置" else bundle.source.ifBlank { "用户导入目录" }) +
                        "  状态：" + if (rt.pluginManager.isEnabled(id)) "已启用" else "未启用（等用户在插件页确认）" +
                        "  许可证：" + bundle.license.ifBlank { "未声明（不可再分发）" }
                )
                if (bundle.description.isNotBlank()) appendLine(bundle.description)
                appendLine()
                appendLine("## 模块（cordis.patch）")
                for (view in bundle.entryViews()) {
                    appendLine("- " + view.id + "  →  " + view.portability.zh + (if (view.disabled) "（平台禁用）" else ""))
                    appendLine("    " + view.name)
                }
                appendLine()
                appendLine("## 能力声明")
                if (bundle.capabilities.isEmpty()) {
                    appendLine("（无）—— 工具模块需要补 plugins/<模块id>.json 才能注册成工具")
                } else {
                    for ((key, cap) in bundle.capabilities) {
                        appendLine("- " + key + "：" + cap.tools.size + " 个工具（" + cap.tools.joinToString { it.name } + "）")
                        if (cap.provides.isNotEmpty()) appendLine("  provides：" + cap.provides.joinToString { it.key })
                    }
                }
                val status = rt.pluginManager.loadStatus(id)
                appendLine("加载状态：" + status.state.name)
                if (status.missing.isNotEmpty()) appendLine("missing：" + status.missing.joinToString("；"))
                status.error?.let { appendLine("错误：" + it) }
                if (bundle.skillDirs.isNotEmpty()) {
                    appendLine()
                    appendLine("## 附带技能目录")
                    appendLine(bundle.skillDirs.joinToString(", ") + "（宿主按 skill.json 加载，可用 /skill 调用）")
                }
                // 细粒度开关：把「被单独关掉的项」如实报出来。
                // 不报的话，用户问「为什么这个工具没了」时模型只能猜成「插件坏了」，
                // 而真实原因是他自己在插件详情页关了一行开关。
                val offItems = PluginGranular.disabledOf(context, id)
                if (offItems.isNotEmpty()) {
                    appendLine()
                    appendLine("## 已单独关闭的项（插件页详情里的细粒度开关）")
                    appendLine(offItems.sorted().joinToString(", "))
                }
                val names = rt.pluginRegistry.toolNamesFor(id)
                if (names.isNotEmpty()) {
                    appendLine()
                    appendLine("## 已注册的工具")
                    appendLine(names.joinToString(", "))
                }
                if (bundle.mcpServers.isNotEmpty()) {
                    appendLine()
                    appendLine("## MCP 服务器")
                    for (s in bundle.mcpServers) appendLine("- " + s.id + " → " + s.url)
                }
                if (bundle.issues.isNotEmpty()) {
                    appendLine()
                    appendLine("## 问题与提示")
                    for (i in bundle.issues) appendLine("- " + i)
                }
            }
        }
    }

    // ─────────────────────── write_plugin_file ───────────────────────

    private fun writePluginFile(context: Context): ToolDef = tool("write_plugin_file") {
        description = "在插件目录里写一个文本文件（仅 plugins/、scripts/、skills/ 三个子目录）。" +
            "用途：把缺的能力声明（plugins/<模块id>.json）、脚本（scripts/xxx.sh）或技能文件" +
            "（skills/<名字>/skill.json）补进插件包，然后调 reload_plugins 生效。" +
            "路径不允许包含 ..；写完后插件仍需用户在插件页启用才会注册工具。"
        string("plugin_id") { description = "插件 id"; required = true }
        string("path") {
            description = "相对插件目录的路径，必须以 plugins/、scripts/ 或 skills/ 开头（如 plugins/auto-review.json）"
            required = true
        }
        string("content") { description = "文件内容（UTF-8）"; required = true; multiLine = true }
        handler { args ->
            val id = args["plugin_id"]?.jsonPrimitive?.content?.trim().orEmpty()
            val rel = args["path"]?.jsonPrimitive?.content?.trim().orEmpty()
            val content = args["content"]?.jsonPrimitive?.content ?: ""
            if (id.isEmpty() || rel.isEmpty()) return@handler "缺少 plugin_id 或 path。"
            if (rel.contains("..")) return@handler "拒绝写入：路径不允许包含 .."
            val firstSeg = rel.removePrefix("./").substringBefore('/')
            if (firstSeg !in WRITABLE_SUBDIRS) {
                return@handler "拒绝写入：path 必须以 " + WRITABLE_SUBDIRS.joinToString(" 或 ") + " 开头。"
            }
            val rt = runCatching { com.mcp.composition.ToolRuntimeHolder.current() }.getOrNull()
                ?: return@handler "插件运行时尚未初始化。"
            // 目录由 PluginManager 给出，不按 id 拼路径：dsh 包的 id 是包名
            // （@scope/name），目录名通常只是短名，拼出来会指到不存在的目录；
            // 顺带也堵住了 id 里塞 ../ 写到插件目录之外的路。
            val root = rt.pluginManager.rootOf(id)
                ?: return@handler "找不到插件 " + id + "。先调 list_plugins 看当前装了哪些。"
            // 必须用 isBuiltin 而不是 isDirectory：内置插件现在解包成真目录（脚本才能跑），
            // 若只看 isDirectory 会把 APK 内容当成可写区，改完下次启动被覆盖。
            if (rt.pluginManager.isBuiltin(id)) {
                return@handler "插件 " + id + " 是 APK 内置来源，不能写入。请另建一个用户插件目录。"
            }
            val target = File(root, rel)
            // 二次校验：realpath 必须仍在插件目录内（防符号链接穿越）。
            if (!target.canonicalPath.startsWith(root.canonicalPath + File.separator)) {
                return@handler "拒绝写入：目标路径越出插件目录。"
            }
            runCatching {
                target.parentFile?.mkdirs()
                target.writeText(content)
            }.getOrElse { e ->
                return@handler "写入失败：" + (e.message ?: e.javaClass.simpleName)
            }
            LogStore.i("PLUGIN", "模型写入插件文件: " + target.absolutePath + " (" + content.length + " 字符)")
            "已写入 " + target.absolutePath + "（" + content.length + " 字符）。调用 reload_plugins 让它生效。"
        }
    }
}
