package com.mcp.composition.plugin

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.documentfile.provider.DocumentFile
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.mcp.NativePageInsets
import com.mcp.R
import com.mcp.composition.ToolRuntimeHolder
import com.mcp.deepseek.AuthPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 插件管理页：列表、详情、启停授权、导入与卸载。
 *
 * ## 授权语义（对齐 dsh）
 *
 * 导入 ≠ 启用。用户目录里的插件默认禁用，打开开关时先弹一次确认（会注册几个工具、
 * 说明会被写进系统提示词），确认后才真正注册。收紧权限（禁用/卸载）不需要确认。
 * 内置插件随 APK 签名发布，默认启用且只能禁用、不能卸载。
 *
 * ## 本地化
 *
 * 本页所有可见文案走 `values/strings.xml` 与 `values-en/strings.xml`（其余页面尚未做
 * 多语言，缺 key 时自动回退中文）。解析层产生的 `issues` 原文不翻译：它们混着第三方
 * 包名与文件名，翻译后反而难以对照日志。
 */
class PluginManagementFragment : Fragment(R.layout.fragment_plugin_management) {

    // ⚠️ 不用 Fragment 级自建 scope（onDestroyView cancel 后永久死，视图重建后导入不再执行）。
    //    这里用 Fragment 的 lifecycleScope（随 Fragment 销毁取消）：导入动作不该因视图短暂销毁而丢。
    private var items: List<DshBundle> = emptyList()

    /** 展开详情的插件 id；刷新时保留，避免拨一下开关就把详情收回去。 */
    private val expanded = linkedSetOf<String>()

    private val safPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? -> if (uri != null) lifecycleScope.launch { importPlugin(uri) } }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        NativePageInsets.apply(view)
        val ctx = requireContext()
        view.findViewById<TextView>(R.id.tvPluginHint)?.text =
            getString(R.string.plugin_hint, File(ctx.filesDir, "plugins").absolutePath)
        view.findViewById<MaterialButton>(R.id.btnPluginBack).setOnClickListener {
            parentFragmentManager.popBackStack()
        }
        view.findViewById<MaterialButton>(R.id.btnPluginComposition).setOnClickListener {
            showComposition()
        }
        view.findViewById<MaterialButton>(R.id.btnPluginReload).setOnClickListener {
            ToolRuntimeHolder.rescanPlugins()
            refresh()
            toast(R.string.plugin_rescanned)
        }
        view.findViewById<MaterialButton>(R.id.btnPluginImport).setOnClickListener {
            safPicker.launch(null)
        }
        refresh()
    }

    private fun showComposition() {
        val runtime = runCatching { ToolRuntimeHolder.get(requireContext(), AuthPrefs(requireContext())) }.getOrNull() ?: return
        val text = runtime.pluginManager.currentComposition { runtime.pluginRegistry.lastErrorFor(it) }
        val scroll = android.widget.ScrollView(requireContext())
        val label = TextView(requireContext()).apply {
            setTextIsSelectable(true)
            setPadding(48, 32, 48, 32)
            textSize = 13f
            typeface = android.graphics.Typeface.MONOSPACE
            this.text = text
        }
        scroll.addView(label)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("当前组合")
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun refresh() {
        val ctx = requireContext()
        val runtime = runCatching { ToolRuntimeHolder.get(ctx, AuthPrefs(ctx)) }.getOrNull()
        items = runtime?.pluginManager?.allPlugins() ?: emptyList()
        view?.findViewById<TextView>(R.id.tvPluginEmpty)?.visibility =
            if (items.isEmpty()) View.VISIBLE else View.GONE

        val manager = runtime?.pluginManager
        val registry = runtime?.pluginRegistry
        view?.findViewById<RecyclerView>(R.id.rvPlugins)?.adapter = PluginAdapter(
            ctx = ctx,
            items = items,
            expanded = expanded,
            isEnabled = { id -> manager?.isEnabled(id) ?: false },
            isBuiltin = { id -> manager?.isBuiltin(id) ?: false },
            rootPath = { id -> manager?.rootOf(id)?.absolutePath.orEmpty() },
            toolNames = { id -> registry?.toolNamesFor(id) ?: emptyList() },
            lastError = { id -> registry?.lastErrorFor(id) },
            loadStatus = { id -> manager?.loadStatus(id) },
            onToggle = { id, enabled -> onToggle(id, enabled) },
            onUninstall = { id -> onUninstall(id) },
            onExpand = { id ->
                if (!expanded.add(id)) expanded.remove(id)
                refresh()
            },
        )
    }

    /** 启用需要确认（会拿到工具面）；禁用直接生效。 */
    private fun onToggle(id: String, enabled: Boolean) {
        if (!enabled) {
            applyToggle(id, false)
            return
        }
        val plugin = items.firstOrNull { it.id == id } ?: return
        val declaredTools = plugin.capabilities.values.sumOf { it.tools.size }
        val desc = plugin.description.trim().ifBlank { getString(R.string.plugin_no_desc) }
        // 有钩子的插件要额外说清楚：它不只会「加工具」，还能拦截已有工具（含 run_bash）。
        // 这句话必须出现在确认弹窗里，而不是只藏在详情页 —— 用户点确认前唯一的拦截点。
        val hookCount = plugin.capabilities.values.sumOf { it.hooks.size }
        var message = getString(R.string.plugin_enable_message, declaredTools, desc)
        if (hookCount > 0) message += "\n\n" + getString(R.string.plugin_enable_hook_warning, hookCount)
        val provideCount = plugin.capabilities.values.sumOf { it.provides.size }
        if (provideCount > 0) message += "\n\n" + getString(R.string.plugin_enable_provides_warning)
        // 需要逐插件授权的高危能力（如 shell）：必须点名列出，用户点确认 = 授予这些键。
        // 不点名就等于「一句话概括了整台设备的命令执行权」，用户没法判断自己同意了什么。
        val provideKeys = plugin.capabilities.values.flatMap { cap -> cap.provides.map { it.key } }
        val grantKeys = PluginCapabilityWhitelist.grantRequiredKeys(provideKeys)
        if (grantKeys.isNotEmpty()) {
            message += "\n\n" + getString(
                R.string.plugin_enable_grant_warning,
                grantKeys.joinToString("、") { key -> capLabel(key) },
            )
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.plugin_enable_title, id))
            .setMessage(message)
            .setNegativeButton(R.string.plugin_cancel, null)
            .setPositiveButton(R.string.plugin_enable_confirm) { _, _ ->
                // 授权在**启用之前**落盘：provides 激活时会读它，顺序反了会先报「未授权」。
                // 这里授予的是「本插件声明的、需要授权的」那些键，不是整个能力表 ——
                // 插件没声明的键不该因为启用一次就获得。
                if (grantKeys.isNotEmpty()) {
                    PluginProvidesGrant.set(requireContext(), id, grantKeys)
                    com.mcp.LogStore.i("PLUGIN", "用户授权插件 " + id + " 能力: " + grantKeys)
                }
                applyToggle(id, true)
            }
            .show()
    }

    /** 能力键的中文名（弹窗里给用户看的）。未登记的新键回落到原始键名，不隐藏。 */
    private fun capLabel(key: String): String = when (key) {
        "fs" -> "文件系统"
        "shell" -> "命令执行"
        "subprocess" -> "后台进程"
        "llm" -> "模型通道"
        else -> key
    }

    private fun applyToggle(id: String, enabled: Boolean) {
        val ctx = requireContext()
        val ok = ToolRuntimeHolder.setPluginEnabled(ctx, id, enabled)
        if (!ok) toast(R.string.plugin_not_found, id)
        refresh()
    }

    private fun onUninstall(id: String) {
        val ctx = requireContext()
        val plugin = items.firstOrNull { it.id == id } ?: return
        if (runCatching { ToolRuntimeHolder.current()?.pluginManager?.isBuiltin(id) == true }.getOrDefault(false)) {
            toast(R.string.plugin_builtin_no_uninstall)
            return
        }
        val toolCount = plugin.capabilities.values.sumOf { it.tools.size }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(getString(R.string.plugin_uninstall_title, id))
            .setMessage(getString(R.string.plugin_uninstall_message, toolCount))
            .setNegativeButton(R.string.plugin_cancel, null)
            .setPositiveButton(R.string.plugin_uninstall) { _, _ ->
                val ok = runCatching { ToolRuntimeHolder.uninstallPlugin(id) }.getOrDefault(false)
                if (ok) {
                    expanded.remove(id)
                    toast(R.string.plugin_uninstalled, id)
                } else {
                    toast(R.string.plugin_uninstall_failed)
                }
                refresh()
            }
            .show()
    }

    private suspend fun importPlugin(treeUri: Uri) {
        val ctx = requireContext()
        val root = DocumentFile.fromTreeUri(ctx, treeUri)
        if (root == null) {
            toast(R.string.plugin_import_no_access)
            return
        }
        val dirName = root.name?.trim()?.takeIf { it.isNotEmpty() } ?: "imported_plugin"
        val result = withContext(Dispatchers.IO) {
            val dir = File(ctx.filesDir, "plugins/$dirName")
            if (dir.exists()) return@withContext 0
            dir.mkdirs()
            var count = 0
            fun copy(source: DocumentFile, dest: File) {
                for (doc in source.listFiles()) {
                    val name = doc.name ?: continue
                    if (doc.isFile) {
                        try {
                            ctx.contentResolver.openInputStream(doc.uri)?.use { input ->
                                File(dest, name).outputStream().use { out -> input.copyTo(out) }
                            }
                            count++
                        } catch (_: Exception) { }
                    } else if (doc.isDirectory) {
                        val sub = File(dest, name)
                        sub.mkdirs()
                        copy(doc, sub)
                    }
                }
            }
            copy(root, dir)
            count
        }
        if (result == 0) {
            toast(R.string.plugin_import_fail, dirName)
            return
        }
        ToolRuntimeHolder.rescanPlugins()
        refresh()
        toast(R.string.plugin_import_ok, dirName, result)
    }

    private fun toast(resId: Int, vararg args: Any) {
        val ctx = context ?: return
        Toast.makeText(ctx, getString(resId, *args), Toast.LENGTH_LONG).show()
    }

}

private class PluginAdapter(
    private val ctx: Context,
    private val items: List<DshBundle>,
    private val expanded: Set<String>,
    private val isEnabled: (String) -> Boolean,
    private val isBuiltin: (String) -> Boolean,
    private val rootPath: (String) -> String,
    private val toolNames: (String) -> List<String>,
    private val lastError: (String) -> String?,
    private val loadStatus: (String) -> PluginLoadStatus?,
    private val onToggle: (String, Boolean) -> Unit,
    private val onUninstall: (String) -> Unit,
    private val onExpand: (String) -> Unit,
) : RecyclerView.Adapter<PluginVH>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PluginVH =
        PluginVH(LayoutInflater.from(parent.context).inflate(R.layout.item_plugin, parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: PluginVH, position: Int) {
        val plugin = items[position]
        val enabled = isEnabled(plugin.id)
        val builtin = isBuiltin(plugin.id)
        val isOpen = plugin.id in expanded

        holder.tvName.text = plugin.id
        holder.tvVersion.text = if (plugin.version.isBlank()) {
            ctx.getString(R.string.plugin_version_unknown)
        } else "v" + plugin.version
        holder.tvDesc.text = plugin.description.ifBlank { ctx.getString(R.string.plugin_no_desc) }

        val toolCount = toolNames(plugin.id).size
        // 有没有浏览器端文件 —— 与「插件界面」页同一个判据（DshClientBundles.find）。
        // 用它决定要不要在状态行后加「入口开关在插件界面」那句；没有前端就没什么可开关的。
        val hasClient = rootPath(plugin.id).isNotBlank() &&
            com.mcp.composition.plugin.DshClientBundles.find(java.io.File(rootPath(plugin.id))) != null
        val statusWord = ctx.getString(if (enabled) R.string.plugin_enabled else R.string.plugin_disabled)
        // 加载状态必须进这一行。它此前只存在于后端（loadStatus 参数传进来却没用），
        // 结果是 PENDING / FAILED 的插件在列表里看起来和正常插件一模一样 ——
        // 用户能看到的只有「已启用」，看不到「其实还在等依赖 / 已经失败了」。
        // 能力提供（provides）让这件事变严重：插件挂了，文件工具会一起不可用，
        // 而列表上毫无提示，用户只会觉得「文件工具坏了」。
        val loadState = loadStatus(plugin.id)
        val stateSuffix = when (loadState?.state) {
            PluginLoadState.PENDING -> "（" + ctx.getString(R.string.plugin_state_pending) + "）"
            PluginLoadState.FAILED -> "（" + ctx.getString(R.string.plugin_state_failed) + "）"
            else -> ""
        }
        holder.tvStatus.text = ctx.getString(
            if (builtin) R.string.plugin_status_builtin else R.string.plugin_status,
            plugin.patch.entries.size, toolCount, statusWord,
        ) + stateSuffix +
            // 有前端界面的插件：明说「开关在哪」。用户找来找去的是**界面入口的显隐**，
            // 那不是这一页的事 —— 这一页管装 / 启停 / 删，显隐在能看见组件的那一页里点。
            (if (hasClient) "　·" + ctx.getString(R.string.plugin_ui_hint) else "")
        // 缺失依赖逐条摊开：只说「等待依赖」等于没说，用户不知道要装什么。
        loadState?.missing?.takeIf { it.isNotEmpty() }?.let { missing ->
            holder.tvStatus.text = holder.tvStatus.text.toString() + "\n" +
                ctx.getString(R.string.plugin_detail_provides_pending, missing.joinToString("；"))
        }
        loadState?.error?.takeIf { it.isNotBlank() }?.let { err ->
            holder.tvStatus.text = holder.tvStatus.text.toString() + "\n" + err
        }

        holder.tvToggle.text = ctx.getString(
            if (isOpen) R.string.plugin_toggle_hide else R.string.plugin_toggle_show
        )
        holder.details.visibility = if (isOpen) View.VISIBLE else View.GONE

        if (isOpen) {
            val views = plugin.entryViews()
            holder.tvModules.text = if (views.isEmpty()) {
                ctx.getString(R.string.plugin_no_modules)
            } else {
                views.joinToString("  |  ") { e ->
                    e.id + "：" + portabilityLabel(ctx, e.portability) +
                        (if (e.disabled) ctx.getString(R.string.plugin_platform_disabled) else "") +
                        (if (e.capabilityCount == 0 && !e.disabled) ctx.getString(R.string.plugin_missing_cap) else "")
                }
            }

            val names = toolNames(plugin.id)
            holder.tvTools.visibility = if (names.isEmpty()) View.GONE else View.VISIBLE
            holder.tvTools.text = ctx.getString(R.string.plugin_detail_tools, names.joinToString(", "))

            val skills = plugin.skillDirs
            holder.tvSkills.visibility = if (skills.isEmpty()) View.GONE else View.VISIBLE
            holder.tvSkills.text = ctx.getString(R.string.plugin_detail_skills, skills.joinToString(", "))

            val servers = plugin.mcpServers.map { it.label.ifBlank { it.id } }
            holder.tvMcp.visibility = if (servers.isEmpty()) View.GONE else View.VISIBLE
            holder.tvMcp.text = ctx.getString(R.string.plugin_detail_mcp, servers.joinToString(", "))

            // 钩子能力必须显式展示：它意味着这个插件能拦截其它工具（包括 run_bash），
            // 属于「比新增工具更强的权限」，用户有权在启用前看到。
            // 提供系统能力（provides）也要摊开：它会替换掉整条能力接缝（例如所有文件读写），
            // 是比钩子更底层的影响，用户必须能在启用前看到「它接管了什么」。
            val provideSpecs = plugin.capabilities.values.flatMap { it.provides }
            val sectionSpecs = plugin.capabilities.values.flatMap { it.promptSections }
            val hookSpecs = plugin.capabilities.values.flatMap { it.hooks }
            if (hookSpecs.isEmpty()) {
                holder.tvHooks.visibility = View.GONE
            } else {
                val targets = hookSpecs.flatMap { it.tools }.distinct()
                val shown = if (targets.contains("*")) ctx.getString(R.string.plugin_hooks_all)
                            else targets.joinToString(", ")
                holder.tvHooks.visibility = View.VISIBLE
                holder.tvHooks.text = ctx.getString(R.string.plugin_detail_hooks, hookSpecs.size, shown)
            }

            // UI 面板数量也照实写出来：它决定插件会不会在输入区多出一张卡，
            // 属于用户可感知的变化，不该只在插件目录里才看得见。
            // 面板数量照实写出来，但不写死「都在输入区」了：slot 现在有两种去处，
            // 用户要能从详情页直接看出会出现在哪，否则会以为面板丢了。
            val uiSpecs = plugin.capabilities.values.flatMap { it.ui }
            val dockCount = uiSpecs.count { !PluginUiSpec.isPageSlot(it.slot) }
            val pageCount = uiSpecs.size - dockCount
            holder.tvHooks.text = listOfNotNull(
                holder.tvHooks.text?.takeIf { hookSpecs.isNotEmpty() }?.toString(),
                // 提供系统能力：写清接管了哪个接缝，以及当前是否真的挂上了。
                // 只看声明是不够的 —— PENDING 的插件声明了也没生效，必须区分开。
                if (provideSpecs.isNotEmpty()) {
                    ctx.getString(R.string.plugin_detail_provides, provideSpecs.joinToString(", ") { it.key })
                } else null,
                if (sectionSpecs.isNotEmpty()) {
                    ctx.getString(R.string.plugin_detail_sections, sectionSpecs.size)
                } else null,
                if (dockCount > 0) ctx.getString(R.string.plugin_detail_ui, dockCount) else null,
                if (pageCount > 0) ctx.getString(R.string.plugin_detail_ui_page, pageCount) else null,
            ).joinToString("\n")
            holder.tvHooks.visibility =
                if (hookSpecs.isEmpty() && uiSpecs.isEmpty() && provideSpecs.isEmpty() && sectionSpecs.isEmpty())
                    View.GONE else View.VISIBLE

            // 插件自带的使用说明：这段会原样进系统提示词，属于用户可感知的行为变化，
            // 必须在启用前就能看到原文（与钩子同一个道理：能影响模型行为的东西都要摊开）。
            val notes = runCatching {
                ToolRuntimeHolder.current()?.pluginManager?.promptNotesOf(plugin)
            }.getOrNull().orEmpty()
            if (notes.isBlank()) {
                holder.tvPrompt.visibility = View.GONE
            } else {
                holder.tvPrompt.visibility = View.VISIBLE
                holder.tvPrompt.text = ctx.getString(R.string.plugin_detail_prompt, notes)
            }

            // 细粒度开关（工具 / 技能 / 钩子 / 提示词段那一层）刻意**不画在这里**：
            // 用户要的是「插件长在界面上的入口要不要显示」，不是给插件内部能力再开一层表。
            // 开关在「插件界面」页 —— 那里能直接看到组件长什么样，关掉立刻消失。
            // 这一页只保留安装 / 启用 / 卸载三件事，不做第二套控制面板。
            holder.tvPath.text = ctx.getString(R.string.plugin_detail_path, rootPath(plugin.id))
            holder.tvLicense.text = ctx.getString(
                R.string.plugin_detail_license,
                plugin.license.ifBlank { ctx.getString(R.string.plugin_detail_license_none) },
            )
        }

        val issues = mutableListOf<String>()
        issues.addAll(plugin.issues)
        lastError(plugin.id)?.let { issues.add(it) }
        holder.tvIssues.visibility = if (issues.isEmpty()) View.GONE else View.VISIBLE
        holder.tvIssues.text = issues.joinToString("\n")

        holder.switchEnabled.setOnCheckedChangeListener(null)
        holder.switchEnabled.isChecked = enabled
        holder.switchEnabled.setOnCheckedChangeListener { _, checked -> onToggle(plugin.id, checked) }

        holder.tvToggle.setOnClickListener { onExpand(plugin.id) }
        holder.card.setOnClickListener { onExpand(plugin.id) }
        holder.btnUninstall.visibility = if (builtin) View.GONE else View.VISIBLE
        holder.btnUninstall.setOnClickListener { onUninstall(plugin.id) }
    }

}

/** 可移植性档位 → 本地化文案。枚举本身保留中文（模型侧与日志共用，见 PluginTools）。 */
private fun portabilityLabel(ctx: Context, p: PluginEntryClassify.Portability): String = ctx.getString(
    when (p) {
        PluginEntryClassify.Portability.MCP -> R.string.plugin_port_mcp
        PluginEntryClassify.Portability.SKILL -> R.string.plugin_port_skill
        PluginEntryClassify.Portability.TOOL -> R.string.plugin_port_tool
        PluginEntryClassify.Portability.CLIENT_UI -> R.string.plugin_port_client_ui
        PluginEntryClassify.Portability.HOST_MODIFICATION -> R.string.plugin_port_host
        PluginEntryClassify.Portability.INFRA -> R.string.plugin_port_infra
        PluginEntryClassify.Portability.UNKNOWN -> R.string.plugin_port_unknown
    }
)

private class PluginVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
    val card: View = itemView.findViewById(R.id.cardPlugin)
    val tvName: TextView = itemView.findViewById(R.id.tvPluginName)
    val tvVersion: TextView = itemView.findViewById(R.id.tvPluginVersion)
    val tvStatus: TextView = itemView.findViewById(R.id.tvPluginStatus)
    val tvDesc: TextView = itemView.findViewById(R.id.tvPluginDesc)
    val tvToggle: TextView = itemView.findViewById(R.id.tvPluginToggle)
    val details: View = itemView.findViewById(R.id.layoutPluginDetails)
    val tvModules: TextView = itemView.findViewById(R.id.tvPluginModules)
    val tvTools: TextView = itemView.findViewById(R.id.tvPluginTools)
    val tvSkills: TextView = itemView.findViewById(R.id.tvPluginSkills)
    val tvMcp: TextView = itemView.findViewById(R.id.tvPluginMcp)
    val tvHooks: TextView = itemView.findViewById(R.id.tvPluginHooks)
    val tvPrompt: TextView = itemView.findViewById(R.id.tvPluginPrompt)
    val tvPath: TextView = itemView.findViewById(R.id.tvPluginPath)
    val tvLicense: TextView = itemView.findViewById(R.id.tvPluginLicense)
    val tvIssues: TextView = itemView.findViewById(R.id.tvPluginIssues)
    val tvGranularTitle: TextView = itemView.findViewById(R.id.tvPluginGranularTitle)
    val layoutGranular: android.widget.LinearLayout = itemView.findViewById(R.id.layoutPluginGranular)
    val switchEnabled: MaterialSwitch = itemView.findViewById(R.id.switchPluginEnabled)
    val btnUninstall: MaterialButton = itemView.findViewById(R.id.btnPluginUninstall)
}
