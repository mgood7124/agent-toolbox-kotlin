package com.mcp.composition

import android.content.Context
import com.mcp.addTodo
import com.mcp.askUserTool
import com.mcp.asyncTaskCancel
import com.mcp.asyncTaskList
import com.mcp.asyncTaskLogs
import com.mcp.asyncTaskStatus
import com.mcp.asyncTaskSubmit
import com.mcp.batchTools
import com.mcp.browserTools
import com.mcp.buildTools
import com.mcp.copyFileTool
import com.mcp.deleteFileTool
import com.mcp.deleteRangeTool
import com.mcp.deleteTodo
import com.mcp.dependencyTools
import com.mcp.diffTools
import com.mcp.editFile
import com.mcp.getBlockTool
import com.mcp.globTool
import com.mcp.grepTool
import com.mcp.importTodos
import com.mcp.listFilesTool
import com.mcp.listTodos
import com.mcp.logTools
import com.mcp.moveFileTool
import com.mcp.multiEditFile
import com.mcp.qualityTools
import com.mcp.readFileTool
import com.mcp.undoEditTool
import com.mcp.runBash
import com.mcp.runBashBg
import com.mcp.bashTaskStatus
import com.mcp.bashTaskLogs
import com.mcp.bashTaskKill
import com.mcp.bashTaskList
import com.mcp.runRoot
import com.mcp.safListRoots
import com.mcp.safOpenDirectory
import com.mcp.safRemoveRoot
import com.mcp.searchAndReadTool
import com.mcp.searchFiles
import com.mcp.searchReplaceTool
import com.mcp.prootStatusTool
import com.mcp.readImageTool
import com.mcp.textToSpeechTool
import com.mcp.transcribeAudioTool
import com.mcp.updateTodo
import com.mcp.wechatTools
import com.mcp.writeFileTool
import com.mcp.browser.WebBrowser
import com.mcp.deepseek.AuthPrefs
import com.mcp.agent.AgentOrchestrator
import com.mcp.skill.SkillManager
import com.mcp.agent.agentWorkflowTool
import com.mcp.skill.skillManagementTools
import com.mcp.ToolPrefs
import com.mcp.preset.Preset
import com.mcp.preset.PresetRuntime
import com.mcp.toolbox.Toolbox

/**
 * Chat/渠道运行时依赖。
 *
 * 这是应用的组合根：只有这里负责把工具、Agent 编排器和 Android Context 组装起来。
 * UI、会话桥接和渠道接入只依赖已经组装好的 [Toolbox]，不再各自维护注册清单。
 */
data class ToolRuntime(
    val toolbox: Toolbox,
    val agentOrchestrator: AgentOrchestrator,
    val skillManager: SkillManager,
    /** 完整工具目录（含用户禁用的工具）。ToolsFragment 用它展示全部工具。 */
    val catalog: ToolCatalog,
    /** 应用上下文。setToolEnabled / refreshTools 需要它来读写 [com.mcp.ToolPrefs]。 */
    val context: Context,
    /** 远程 MCP 连接管理（Client 方向）：接收远程工具并注册进 toolbox。 */
    val remoteRegistry: com.mcp.McpRemoteRegistry,
    /**
     * 子 Agent 编排运行时（照抄 deepseek-harness 接缝，详见 docs/dsh-subagent-port.md）。
     *
     * ⚠️ **暂未接管工具面**：模型当前看到的仍是旧的 `delegate_to_agent` 系列。
     * 旧入口保留到工具面切换那一步，届时本对象成为唯一入口。
     */
    val subagentRuntime: com.mcp.core.subagent.SubagentRuntime,
    /**
     * 插件管理器（dsh 包 / 本地插件包）：扫描、启停、卸载，产出可注册的插件工具。
     *
     * 插件工具已经由 [PluginRegistry] 注册进 [toolbox]，这里只暴露管理面：
     * UI 需要在「当前组合」里列出插件、在详情页看模块分类与错误。
     */
    val pluginManager: com.mcp.composition.plugin.PluginManager,
    /** 插件注册簿：插件 id → 已注册工具名（精确回收的依据）。 */
    val pluginRegistry: com.mcp.composition.plugin.PluginRegistry,
) {
    /**
     * 释放**本实例**持有的资源。
     *
     * 注意不要在这里销毁 [WebBrowser]：运行时是「实例级」的（ChatBridge.destroy() 会被
     * 停本地 Web API 服务、会话 Fragment 销毁等路径触发），而 WebBrowser 是进程级单例，
     * 被顺带拆掉会让浏览器工具此后一直操作死会话。真正的浏览器释放见 [WebBrowser.destroy]，
     * 由 App/UI 生命周期在退出时调用（MainActivity.onDestroy isFinishing）。
     */
    fun destroy() {
        destroyed = true
        // 先摘事件面包屑：它的两个钩子挂在**本实例**的 toolbox 上，本实例要没了，
        // 留着的订阅会让「已销毁的运行时」继续往插件目录写事件（进程级单例 + 实例级 toolbox 的坑）。
        // 传 toolbox 是为了「只摘自己那一份」：单例可能已经挂到重建后的新运行时上，
        // 这里若无条件 stop，会把新实例刚接好的订阅一起摘掉。
        runCatching { com.mcp.composition.plugin.PluginEventBreadcrumb.stop(toolbox) }
            .onFailure { com.mcp.LogStore.w("PLUGIN", "停止事件面包屑失败（已忽略）: " + it.message) }
        agentOrchestrator.destroy()
        remoteRegistry.stopPolling()
    }

    /** 是否已被 [destroy] 释放（Holder 据此丢弃旧实例、按需重建）。 */
    @Volatile
    var destroyed: Boolean = false
        private set

    /**
     * 重新扫描技能目录并注册脚本工具（导入/删除/移动技能后调用）。
     * 先注销全部已注册的脚本工具，再重新 discover，避免残留失效工具。
     */
    fun rescanPlugins() {
        pluginManager.reloadAll()
        // 新导入的插件可能带 skills/：只重扫插件不会把技能目录接进来。
        runCatching { skillManager.reloadAll() }
            .onFailure { e -> com.mcp.LogStore.w("PLUGIN", "重扫插件后重扫技能失败: " + e.message) }
        // 新启用的插件第一次拿到快照就靠这里（它没经过 setPluginEnabled 那条路径）。
        publishSkillSnapshot("插件重扫")
        SessionToolboxes.rebuildAll()
        com.mcp.ChatBridge.notifyToolTopologyChanged()
        // 自定义页面：独立 WebView，收不到 ChatBridge 的流，只能靠这条进程内回调。
        notifyTopologyListeners("插件重扫")
    }

    /**
     * 通知所有拓扑监听器（自定义页面重铺用）。
     *
     * 一个监听器抛错不能拦住其余：页面可能已经销毁，而那不该影响别的页面。
     */
    private fun notifyTopologyListeners(reason: String) {
        for (listener in topologyListeners) {
            runCatching { listener() }
                .onFailure { e -> com.mcp.LogStore.w("PLUGIN", reason + " 通知自定义页面失败: " + e.message) }
        }
    }

    /**
     * 用户切换某个插件的启用状态（插件页开关调用）。
     *
     * ## 禁用方向为什么不在这个方法里收尾
     *
     * 工具面变化后要跟三件事：[SessionToolboxes.rebuildAll]（会话桶是工具箱**快照**，不会自己跟随）、
     * [com.mcp.ChatBridge.notifyToolTopologyChanged]（DeepSeek 逆向协议只在会话首条消息注入工具清单）、
     * 技能重扫（插件自带 skills/ 也要跟着启停）。以前是在这里手写一遍 —— 与卸载路径各写一遍，
     * 谁新增一个注册点都得记得两边都改。
     *
     * 现在禁用方向挂在 [PluginRegistry.onDeactivated] 上：插件账本 release（工具 / 钩子 / 面板全撤）
     * **之后**由注册表回调，接线在 [ToolRuntimeFactory.create]。这比塞进 DisposableBag 更可靠 ——
     * bag 是逆序回放，后登记的收尾会最先跑，等于「工具还没撤就先重建会话桶」。
     *
     * 启用方向仍然在这里现做：注册侧本来就要广播一次，顺手把技能重扫放在同一条路径上。
     */
    fun setPluginEnabled(id: String, enabled: Boolean): Boolean {
        val ok = pluginManager.setEnabled(id, enabled)
        if (ok && enabled) publishPluginTopology("插件启用：" + id)
        return ok
    }

    /**
     * 切换插件里**某一项**能力的开关（插件详情页每一行的小开关调用）。
     *
     * 与 [setPluginEnabled] 的区别只是粒度：这里动的是「这个插件愿意贡献哪几件东西」，
     * 整插件授权不变。收尾走同一条 [publishPluginTopology] —— 工具面、会话桶、协议层、
     * 技能重扫四件事一件都不能少，否则关掉一个工具之后模型那边还看得见它的 schema。
     *
     * 工具类改动要**重新装载整个插件**：工具定义是在 [PluginManager] 里构造好的，
     * 只改开关不会让已注册的 def 消失。走 [PluginManager.reloadAll] 会按新开关重算
     * （它内部读的是同一份偏好），代价是一次目录扫描 —— 用户点一下开关，这个量级可接受。
     *
     * @return 是否真的变了（值没变返回 false，调用方跳过重建）
     */
    fun setPluginItemEnabled(
        id: String,
        kind: com.mcp.composition.plugin.PluginGranular.Kind,
        name: String,
        enabled: Boolean,
    ): Boolean {
        val changed = com.mcp.composition.plugin.PluginGranular
            .setAllowed(context, id, kind, name, enabled)
        if (!changed) return false
        // 三项能力各自的最快恢复路径：
        //  · 工具 / 面板 / 钩子 / 提示词段 —— 都在插件装载时构造，必须整包重载；
        //  · 技能 —— 走 skillSources() 现算，publishPluginTopology 里的 reloadAll 会重扫。
        // 统一走重载 + 拓扑广播，不为省一次扫描而分支（分支越多，漏一条就越难查）。
        val ok = runCatching { pluginManager.reloadAll() }.isSuccess
        publishPluginTopology("插件细粒度开关：" + id + " " + kind.key + ":" + name + "=" + enabled)
        com.mcp.LogStore.i(
            "PLUGIN",
            "细粒度开关：插件=" + id + " 项=" + kind.key + ":" + name +
                " 启用=" + enabled + " 重载成功=" + ok,
        )
        return true
    }

    /**
     * 插件启停 / 卸载之后的统一收尾：技能重扫 → 会话桶重建 → 协议层广播。
     *
     * 三条的顺序有意如此：
     *  1. 技能重扫要先做 —— 它会注销/注册一批 `skill_*` 工具，属于工具面的一部分；
     *  2. 会话桶按「重扫完之后」的工具箱重建，否则桶里还是旧快照；
     *  3. 广播放最后：协议层要拿的也是最终的工具清单。
     */
    /**
     * 插件拓扑变化（启停 / 重扫 / 细粒度开关）的**进程内**监听器。
     *
     * 为什么需要：自定义页面是独立的 WebView，不在 [ChatBridge] 的实例列表里，
     * 收不到 `emit` 推的事件。而它同样挂着插件组件 —— 插件被禁用后页面还画着
     * 已经撤掉的组件，点一下就是「unknown tool」。
     *
     * 用 CopyOnWriteArrayList：回调里可能同步触发页面重绘，遍历时增删会并发修改。
     */
    private val topologyListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** 注册拓扑变化监听（重复注册幂等）。 */
    fun addTopologyListener(listener: () -> Unit) {
        if (listener !in topologyListeners) topologyListeners.add(listener)
    }

    /** 注销拓扑变化监听。 */
    fun removeTopologyListener(listener: () -> Unit) {
        topologyListeners.remove(listener)
    }

    internal fun publishPluginTopology(reason: String) {
        // 插件自带的 skills/ 也要跟着启停：只改工具注册表会留下「插件禁用、技能脚本还能调」。
        // reloadAll 会按新状态重取 skillSources（provider 现取），并注销不再可见的脚本工具。
        runCatching { skillManager.reloadAll() }
            .onFailure { e -> com.mcp.LogStore.w("PLUGIN", reason + " 后重扫技能失败: " + e.message) }
        // 技能刚重扫完，插件脚本能读到的清单必须同步更新 —— 否则禁用插件自带的技能后，
        // 脚本仍按旧快照认为它可用（预检通过、真调却 unknown tool）。
        publishSkillSnapshot(reason)
        SessionToolboxes.rebuildAll()
        com.mcp.ChatBridge.notifyToolTopologyChanged()
        // 自定义页面：独立 WebView，收不到 ChatBridge 的流，只能靠这条进程内回调。
        notifyTopologyListeners(reason)
    }

    /**
     * 卸载插件（插件页「卸载」调用）。
     *
     * 与 [setPluginEnabled] 同样三件事，外加删目录：插件工具已注册进全局 toolbox，
     * 只删文件不注销会留下「调用报 unknown tool 的幽灵工具」。返回 false 表示
     * 插件不存在或为内置来源（内置只能禁用，见 PluginManager.uninstall）。
     */
    fun uninstallPlugin(id: String): Boolean {
        // 收尾（技能重扫 + 会话桶重建 + 协议层广播）由注册表的 onDeactivated 回调负责，
        // 与禁用方向同一条路径 —— 这里不再手写第三份。
        return pluginManager.uninstall(id)
    }

    fun rescanSkills() {
        skillManager.reloadAll()
        // 技能重扫的第二个入口（导入/删除技能、预设切换都走这里）：清单快照同样要刷新。
        publishSkillSnapshot("技能重扫")
        // 技能脚本工具重扫后，各会话桶按自己的白名单跟随重建。
        SessionToolboxes.rebuildAll()
        // 技能工具重扫后 PTC SDK 段（程序内可见工具签名）同步刷新。
    }

    /**
     * 刷新每个**已启用**插件目录下的技能清单快照（`.cache/skills.json`）。
     *
     * ## 触发时机（三处，缺一不可）
     *
     *  1. 插件启用（[publishPluginTopology]）—— 启用后插件脚本第一次拿到的就是最新清单；
     *  2. 重扫插件（[rescanPlugins]）—— 新导入的插件走这条路，没经过开关；
     *  3. 重扫技能（[rescanSkills]）—— 导入 / 删除技能、预设切换后清单必然变了。
     *
     * 三处都调同一个入口：新增「技能清单会变」的路径时，只需要记得调这一个方法。
     *
     * ## 为什么失败只记日志
     *
     * 快照是**派生数据**，不是事实来源：写不出来最多是插件读到旧清单（脚本侧本就该
     * 容忍 `generatedAt` 过期），绝不能因此让「启用插件」「启用技能」这两个用户动作失败。
     */
    private fun publishSkillSnapshot(reason: String) {
        runCatching {
            com.mcp.composition.plugin.PluginSkillSnapshot.writeAll(
                pluginRoots = pluginManager.enabledRoots(),
                skills = skillManager.allSkills(),
                filesDir = context.filesDir,
            )
        }.onFailure { e ->
            com.mcp.LogStore.w("PLUGIN", reason + " 后刷新技能快照失败: " + e.message)
        }
    }

    /**
     * 用户切换某个工具的启用/禁用状态：
     *  1. 持久化到 [com.mcp.ToolPrefs]（下次启动 App 时按此状态注册）；
     *  2. 立即同步到当前 [toolbox]（LLM 下一次请求工具列表就看到变化）。
     *
     * 关闭时 toolbox.unregister → LLM 请求工具列表看不到该工具、
     * 调用时会返回 {"error":"unknown tool: xxx"}，不会打断会话。
     * 打开时 toolbox.register → LLM 能看到并调用。
     */
    fun setToolEnabled(toolName: String, enabled: Boolean) {
        ToolPrefs.setEnabled(context, toolName, enabled)
        if (enabled) {
            // 当前预设有白名单时不让开关越界：否则用户把白名单外的工具打开后，
            // 它会直接进 toolbox 被模型看到，破坏「极简/PTC 只见白名单」的契约。
            val allowed = preset?.allows(toolName) ?: true
            if (allowed && toolbox.get(toolName) == null) {
                val tool = catalog.all().find { it.name == toolName } ?: return
                toolbox.register(tool)
            }
        } else {
            toolbox.unregister(toolName)
        }
        // PTC 模式下 toolbox 变化后 SDK 签名需要同步刷新，否则模型看到的程序内工具签名过期。
        // 各会话桶按新开关跟随重建（工具可见性是会话级隔离的一部分）。
        SessionToolboxes.rebuildAll()
    }

    /**
     * 用户切换某个**技能**的启用/禁用状态。
     *
     * 必须经 [SkillManager.setEnabled]，不能由 UI 直接写 [com.mcp.core.skill.SkillPreferences]：
     * 后者只落盘，运行时的 `def.enabled` 与脚本工具的注册/注销都不动。表现是
     * 「开关显示已启用，但 skill_list 仍报 enabled:false、该技能的脚本工具也调不到」，
     * 要等下一次 rescanSkills() 重读偏好才自愈 —— 而那可能迟迟不来。
     *
     * 语义与 [setToolEnabled] 对称：一个入口同时管「持久化 + 立即生效」，
     * 不给「盘上状态」与「运行态」留分叉的机会（AGENTS.md §1.2）。
     *
     * @return false 表示运行态里没有这个技能（名称对不上），调用方应回滚 UI 开关。
     */
    fun setSkillEnabled(name: String, enabled: Boolean): Boolean {
        val applied = skillManager.setEnabled(name, enabled)
        if (!applied) return false
        // 与 setToolEnabled 同理：脚本工具进/出 toolbox 后，PTC SDK 签名与
        // 各会话桶的白名单都要跟随重建，否则模型看到的工具清单与实际注册不一致。
        SessionToolboxes.rebuildAll()
        return true
    }

    /**
     * 批量切换一组工具的启用状态（工具页的「整组开关」用）。
     *
     * 为什么不循环调 [setToolEnabled]：后者每次都要 `catalog.all()` 重建整个工具目录
     * （近百个 ToolDef 构造）再 linear find——浏览器组 30 个工具就是 30 次全量重建。
     * 这里一次性建 name→ToolDef 索引，复杂度从 O(组大小 × 目录大小) 降到 O(目录大小 + 组大小)。
     *
     * 语义与 [setToolEnabled] 完全一致（含预设白名单把守），只是省掉了重复劳动：
     *  - 启用时逐个校验 `preset.allows(name)`，白名单外的不注册（也不写偏好，避免假开关）；
     *  - 关闭时无条件 unregister（关掉永远安全）。
     *
     * @param toolNames 目标工具名（不在目录里的名字静默忽略）
     * @param enabled   true 启用 / false 禁用
     * @return 实际生效（被改写偏好）的工具数——被预设挡住的不计入，供 UI 提示用。
     */
    fun setToolsEnabled(toolNames: Collection<String>, enabled: Boolean): Int {
        if (toolNames.isEmpty()) return 0
        val wanted = toolNames.toHashSet()
        val byName = catalog.all().associateBy { it.name }
        var applied = 0
        for (name in wanted) {
            val tool = byName[name] ?: continue
            if (enabled) {
                val allowed = preset?.allows(name) ?: true
                if (!allowed) continue
                ToolPrefs.setEnabled(context, name, true)
                if (toolbox.get(name) == null) toolbox.register(tool)
            } else {
                ToolPrefs.setEnabled(context, name, false)
                toolbox.unregister(name)
            }
            applied++
        }
        return applied
    }

    /**
     * 全量重扫：清空 toolbox，按「[com.mcp.ToolPrefs] ∩ 当前预设白名单」重新注册。
     * 用于「恢复默认」按钮、或外部修改了 ToolPrefs 后强制同步。
     *
     * 走 [PresetRuntime.apply] 而不是自己扫，是为了让预设的三件事
     * （工具集 / 系统提示词 / 能力接缝）始终一起生效，不会出现「工具已切到极简、
     * 提示词还是完整版」这种半切换状态。
     */
    fun refreshTools() {
        PresetRuntime.apply(context, this, PresetRuntime.current)
    }

    /**
     * 切换会话预设（极简模式 / 完整模式 / 用户自定义），立即热生效**并持久化全局用户偏好**。
     * 仅用于「用户主动选择」；打开会话时的运行时同步请用 [activatePreset]。
     * @return 切换后的预设；null 表示回到全量模式。
     */
    fun setPreset(presetId: String?): Preset? = PresetRuntime.select(context, this, presetId)

    /**
     * 把某个会话的预设作用到运行时，但**不改写全局用户偏好**（persistPreference=false）。
     *
     * 用于打开会话时的同步（[com.mcp.ChatBridge.applySessionPreset]）——会话预设是会话级状态，
     * 不应污染用户偏好，否则「打开一个完整模式旧会话」会覆盖用户选的极简偏好，新建会话随之回落完整。
     *
     * @return 生效的预设；null 表示回到全量模式。
     */
    fun activatePreset(presetId: String?): Preset? =
        PresetRuntime.select(context, this, presetId, persistPreference = false)

    /** 当前生效的预设（null = 全量模式）。 */
    val preset: Preset? get() = PresetRuntime.current
}

object ToolRuntimeFactory {
    /**
     * 组装应用运行时：Toolbox + AgentOrchestrator + SkillManager + ToolCatalog。
     *
     * 注册策略：
     *  - [ToolCatalog.all()] 返回全部工具定义（不区分启用/禁用）；
     *  - 按 [ToolPrefs.isEnabled] 过滤后注册进 toolbox（用户禁用的不注册，
     *    LLM 请求工具列表时看不到，调用时返回 unknown tool）；
     *  - [ToolRuntime.setToolEnabled] 让用户在「工具」页面切换状态后即时生效，
     *    下次启动 App 时按 ToolPrefs 持久化状态重新注册。
     */
    fun create(context: Context, auth: AuthPrefs): ToolRuntime {
        val appContext = context.applicationContext
        val toolbox = Toolbox()
        val orchestrator = AgentOrchestrator(auth, toolbox, appContext)

        // 插件系统：先扫插件目录，**但不注册任何工具**。
        //
        // 顺序为什么要排在技能之前：插件包里可以带 skills/&lt;name&gt;/ 目录，
        // 那些技能必须由 SkillManager 在 discoverAndLoad 时经 [PluginSkillSource] 一并加载。
        // 因此这里先建出 PluginManager 拿到「有哪些插件技能目录」，再交给 SkillManager。
        //
        // ⚠️ discoverAndLoad 必须保持**轻量**：与技能系统同样的约束（见 SkillManager 里那段
        // 「不能在这里装依赖，否则首启黑屏」的注释）。插件加载只读文件、构造定义，不执行脚本。
        val pluginRegistry = com.mcp.composition.plugin.PluginRegistry(appContext, toolbox)
        // 插件被禁用 / 卸载（账本 release 完，工具、钩子、面板都撤干净）之后的收尾：
        // 重扫技能（插件自带 skills/ 也要跟着下线）→ 重建会话桶 → 通知协议层重发工具清单。
        //
        // 为什么在这里回填而不是构造时传：回调要调 skillManager，而 skillManager 的构造需要
        // pluginManager（extraSources 读插件 skills 目录），pluginManager 又要先有 registry —— 顺序绕不开。
        // 把宿主的子智能体生命周期事件转给 dsh 插件（它们可能订了 subagent/start|end）。
        //
        // 为什么在这里：这是唯一同时知道「本机子智能体在跑」和「已加载了哪些 dsh 插件」的地方。
        // 不接的话，插件订了 subagent/end 也永远收不到 —— 而它在 dsh 里是能收到的。
        runCatching {
            com.mcp.agent.AgentLifecycle.subscribeAll { ev ->
                val payload = when (ev) {
                    is com.mcp.agent.AgentEvent.Start -> kotlinx.serialization.json.buildJsonObject {
                        put("id", kotlinx.serialization.json.JsonPrimitive(ev.subSessionId ?: ("" + ev.taskId)))
                        put("label", kotlinx.serialization.json.JsonPrimitive(ev.label))
                        put("parent", kotlinx.serialization.json.JsonPrimitive(ev.parentSessionId))
                        put("phase", kotlinx.serialization.json.JsonPrimitive("start"))
                    }
                    is com.mcp.agent.AgentEvent.End -> kotlinx.serialization.json.buildJsonObject {
                        put("id", kotlinx.serialization.json.JsonPrimitive(ev.subSessionId ?: ("" + ev.taskId)))
                        put("label", kotlinx.serialization.json.JsonPrimitive(ev.label))
                        put("parent", kotlinx.serialization.json.JsonPrimitive(ev.parentSessionId))
                        put("phase", kotlinx.serialization.json.JsonPrimitive("end"))
                        put("stopReason", kotlinx.serialization.json.JsonPrimitive(ev.stopReason.name))
                        put("summary", kotlinx.serialization.json.JsonPrimitive(ev.summary.take(500)))
                    }
                    else -> null
                } ?: return@subscribeAll
                val name = if (ev is com.mcp.agent.AgentEvent.Start) "subagent/start" else "subagent/end"
                com.mcp.composition.plugin.DshRuntime.emitHostEvent(name, payload)
            }
        }.onFailure { e -> com.mcp.LogStore.w("DSH", "订阅子智能体生命周期失败: " + (e.message ?: "")) }

        pluginRegistry.onDeactivated = onDeactivated@{ plugin ->
            // 运行时还没装配完（本回调可能在 create() 中途触发，或已被 destroy）：此刻会话桶与
            // 协议层都还是空的，能用且该用的只有「缓存里那份运行时」。技能清单不用担心 ——
            // skillManager 建好时本来就会按最新启用状态扫一遍（见下面的构造参数）。
            val rt = ToolRuntimeHolder.live() ?: return@onDeactivated
            rt.publishPluginTopology("插件停用：" + plugin)
        }
        // 第三个参数把 toolbox 交给 PluginManager：能力声明里的 `hooks[]` 才有地方挂。
        // 不传的话插件只能新增工具、不能干预已有工具（钩子静默跳过，不报错）。
        val pluginManager = com.mcp.composition.plugin.PluginManager(appContext, pluginRegistry, toolbox)

        // 插件技能目录的可见性：core 的 SkillRepository 要按「插件是否启用」过滤
        // `/skill` 列表，但它读不到 app 的 PluginPrefs。这里登记一个按目录判定的函数，
        // 必须在 SkillManager / SkillRepository 扫描之前生效（所以放在建完 manager 之后立刻赋值）。
        com.mcp.core.skill.PluginSkillScope.isDirEnabled = { dir -> pluginManager.isSkillDirEnabled(dir) }

        // 技能系统：加载技能并把技能绑定的脚本注册为真实工具（skill_<技能名>_<脚本名>）。
        // 借鉴 browser-use 的 skill 机制：技能 = markdown 知识 + 可执行脚本能力。
        val skillManager = SkillManager(
            appContext,
            toolbox,
            extraSources = pluginManager.skillSources(),
            // 现取而不是构造快照：插件在运行期导入/启用后，reloadAll() 必须能看到新目录。
            extraSourcesProvider = { pluginManager.skillSources() },
        )
        skillManager.discoverAndLoad()

        // 远程 MCP 连接管理（Client 方向）：需先于 catalog 建好——catalog 里
        // 的 mcp_* 管理工具要惰性引用它。
        val remoteRegistry = com.mcp.McpRemoteRegistry(appContext, toolbox).also { reg ->
            // 远程 MCP 增删服务 / 工具集变化后必须广播，否则模型看到的工具清单停在旧版本：
            // DeepSeek 逆向协议只在**会话首条消息**注入工具清单，中途变更不会被感知。
            //
            // ⚠️ 这条回调此前**从未被赋值**（onTopologyChanged 全仓只有声明与读取），
            // 于是 McpRemoteRegistry 内部 5 处 notifyTopologyChanged() 全部空转 ——
            // 与已正确接线的姊妹机制 notifyProfileConfigChanged 同模式，这里补上。
            reg.onTopologyChanged = { com.mcp.ChatBridge.notifyToolTopologyChanged() }
        }

        // 工具目录：抽出到 [ToolCatalog]，与 ToolsFragment 共用。
        // batchTools 需要反向引用最终注册完成的 Toolbox，所以传 lazy provider。
        val catalog = ToolCatalog(
            com.mcp.composition.modules.ToolModuleContext(
                appContext, auth, orchestrator, skillManager, { toolbox }, { remoteRegistry },
            ),
        )
        // 编排器要能按名字补「执行类工具」给 Worker：Router 预设下 toolbox 里只有派活工具，
        // 从里面补不到任何动手能力（见 AgentOrchestrator 的 workerExtraTools）。
        orchestrator.catalogRef = catalog

        // 按 ToolPrefs 状态注册启用的工具。用户禁用的不注册 → LLM 看不到。
        //
        // 委派工具再过一道**后端能力**门控：目录里始终有它们（工具页要靠all()
        // 渲染完整目录才能把委派行置灰），但弱协议后端下不能真注册 ——
        // 注册了模型就会去调，然后要么把工具名当正文吐出来，要么反复重试必然失败的调用。
        val agentCapable = com.mcp.core.llm.AgentCapability.supportsSubagent(auth.getBackend())
        catalog.all().forEach { tool ->
            if (!ToolPrefs.isEnabled(appContext, tool.name)) return@forEach
            if (!agentCapable && com.mcp.core.llm.AgentCapability.isSubagentTool(tool.name)) return@forEach
            toolbox.register(tool)
        }

        // 插件系统：在**内置工具注册之后**加载并注册插件工具。
        //
        // 顺序不能反：Toolbox.register 是 `tools[name] = tool`（后写覆盖），而
        // PluginRegistry.register 靠 `toolbox.get(name) != null` 检出同名冲突。
        // 插件若先注册，内置工具随后会静默把它覆盖掉 —— 冲突检测看不到任何东西，
        // 表现就是「插件工具列表里有、调用却跑到内置实现」。反过来插件后注册，
        // 撞名时能被检出、跳过并记进插件详情页。
        //
        // 插件附带的 skills/ 不受这个顺序影响：skillSources() 是**按目录扫描**的，
        // 上面 SkillManager 初始化时已经拿到路径（见 PluginManager.skillSources 的注释）。
        pluginManager.discoverAndLoad()

        // 冷启动也要有技能清单快照：上面三条（启用/重扫插件/重扫技能）都只在用户动作后才跑，
        // 而插件脚本可能开机后第一句就开始预检。技能刚 discoverAndLoad 完、插件启用状态刚读出来，
        // 这一刻正是最准的时机。失败只记日志（快照是派生数据，见 PluginSkillSnapshot 注释）。
        runCatching {
            com.mcp.composition.plugin.PluginSkillSnapshot.writeAll(
                pluginRoots = pluginManager.enabledRoots(),
                skills = skillManager.allSkills(),
                filesDir = appContext.filesDir,
            )
        }.onFailure { e -> com.mcp.LogStore.w("PLUGIN", "启动时刷新技能快照失败: " + e.message) }

        // 插件工具注册完毕后同步一次会话桶：如果启动早期已经有会话 bucket 被建出来
        // （例如上一轮进程残留的页面先恢复了），它的快照里不会有刚注册的插件工具。
        // 初始化阶段通常还没有 bucket，这里是空操作；有则补上，避免「新装的插件要重开会话才出现」。
        SessionToolboxes.rebuildAll()

        // 子 Agent 编排运行时（照抄 deepseek-harness 接缝）：
        // 子会话日志独立落盘，后端注册表在 :core 接缝里，provider 由 app 层提供。
        val subagentStore = com.mcp.data.subagent.SubagentSessionStore(
            root = java.io.File(appContext.filesDir, "subagent"),
        )
        // 会话列表的子 Agent 目录读它（新接缝的子会话日志是唯一事实，旧的 AgentChildCatalog 已随旧工具面下线）。
        com.mcp.agent.subagent.ChildSessionIndex.bind(subagentStore)
        val subagentFactory = com.mcp.agent.subagent.OrchestratorAgentFactory(
            orchestrator = orchestrator,
            store = subagentStore,
            onWarn = { com.mcp.LogStore.w("AGENT", it) },
        )
        val subagentManager = com.mcp.core.subagent.SubagentManager(
            factory = subagentFactory,
            lifecycle = com.mcp.agent.subagent.AppLifecycleBridge,
            deliverToParent = { sessionId, notice ->
                // 结算通知走既有的易失段通路投递（AGENTS.md §1.3：下层不反向依赖上层）。
                com.mcp.agent.subagent.AppSubagentBridge.publish(
                    sessionId,
                    notice.text,
                    // 子→父的普通消息没有结算语义（childId 为空），不该被画成「任务完成卡片」。
                    if (notice.childId.isEmpty()) null else com.mcp.agent.subagent.AgentNoticeInfo(
                        originId = notice.childId,
                        label = notice.childLabel,
                        status = notice.stopReason?.wire ?: "completed",
                        kind = "subagent",
                        summary = notice.text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty(),
                    ),
                )
            },
            onWarn = { com.mcp.LogStore.w("AGENT", it) },
            // 深度到顶的子 Agent 拿不到 send_message（工具面按深度预算发放），
            // 给它写「结束前先发消息」就是教它调用一个不存在的工具。
            childCanMessageParent = { depth -> depth < com.mcp.agent.AgentDepth.maxDepth },
            // 深度上限**必须显式传**：不传就是 core 的默认 1，而设置页允许调到 10。
            //
            // 真机后果：用户把「委派深度」调到 3，工具面按 3 发放（`task.depth < AgentDepth.maxDepth`），
            // 子 Agent 看得见 subagent 工具；可真去调时 `SubagentManager` 用自己那份 1 拦，
            // 报「委派深度超限」—— 同一条规则写在两处、值不同，用户只会觉得「设了没用，还报错」。
            // 传 lambda 而不是当场取值：设置页改深度后要立刻生效，
            // 而这个对象活到进程结束，快照成 Int 就得重启才认。
            maxDepthProvider = { com.mcp.agent.AgentDepth.maxDepth },
        ).apply {
            // 同团队判定：两个会话往上追到同一棵子 Agent 树的根就算同队。
            //
            // 接在这里而不在 :core 里实现：TeamRoot 要读子会话索引，那是 :app 的东西，
            // :core 不应反过来依赖上层。没接时默认“只有自己才算同队”，保持旧行为。
            sameTeam = { a, b ->
                if (a == b) true
                else runCatching { com.mcp.team.TeamRoot.of(a) == com.mcp.team.TeamRoot.of(b) }
                    .getOrDefault(false)
            }
        }
        // 原生子 Agent 面板要问运行时「谁在跑」，这里登记进程级句柄（AGENTS.md §1.3）。
        val subagentRuntime = com.mcp.core.subagent.SubagentRuntime(subagentManager).also { rt ->
            rt.registerProvider(com.mcp.agent.subagent.KotlinSubagentProvider("spawn"))
            rt.bindProviderRemoval { com.mcp.LogStore.i("AGENT", "子 Agent 后端已注销: " + it) }
        }
        com.mcp.composition.SubagentRegistry.bind(subagentRuntime)

        // 「这次工具调用属于哪个会话」的唯一读法（AGENTS.md §1.2 的单点）：
        // 子 Agent 优先用自己的子会话 id —— 它跑在后台作用域里，前台会话上下文对它无效；
        // 拿不到子会话 id（主控链路、工具页手动执行）才回落到执行期会话上下文。
        // 早前这里用的是进程级单值 PtcAudit：多会话并发时拿到的是「最后一个 bind 的」
        // 那个会话，结算通知会投进别人的会话，为空时则被整条丢掉。
        fun currentAgentSession(): String {
            // ⚠️ 顺序：**执行期上下文优先**。
            //
            // 原先反着来（子任务 ThreadLocal 优先、SessionElement 兜底），真机表现为
            // 「同一个子 Agent 里，claim 失败几次后又能成功」——间歇性 UNAUTHORIZED。
            //
            // 原因：currentTaskTl 是 ThreadLocal + asContextElement，而工具协程在
            // executeFilteredTool 里又套了一层 withContext(SessionElement)，嵌套切换时
            // 那层 ThreadLocal 可能读到 null；SessionElement 则是**专为跨线程/跨协程**
            // 设计的，由 withContext 显式绑定，不会漏。
            //
            // 主控链路没有 SessionElement，自然落到子任务 ThreadLocal → 空，语义不变。
            val ctx = com.mcp.ptc.currentSessionId()
            if (!ctx.isNullOrBlank()) return ctx
            return orchestrator.currentAgentSessionId().orEmpty()
        }
        // 工具面绑定：新接缝的模型可见工具靠它拿到运行时与当前会话归属
        //（AGENTS.md §1.3：:core 不认识这些，由 app 层注入）。
        com.mcp.core.subagent.tool.SubagentToolBinding.apply {
            runtime = subagentRuntime
            // 会话归属走执行期上下文（SessionElement），不是进程级单值 PtcAudit：
            // 多会话并发时后者是「最后一个 bind 的」那一个，投递会落到别人的会话上，
            // 为空时结算通知会被整条丢掉——表现为「子 Agent 跑完了，主控收不到」。
            parentSessionId = { currentAgentSession() }
            // send_message 的发送方身份：子 Agent 靠它认出「父会话」并把结果交回去。
            currentSessionId = { currentAgentSession() }
            // 深度取两者较大值：`AgentDepth` 是协程上下文下传的（跨线程稳），
            // `currentAgentDepth()` 是 ThreadLocal 兜底。注释一直写着「取 max」，
            // 实现却只取了 AgentDepth —— 一边丢就整段退回 0，深度上限随之失效。
            parentDepth = {
                maxOf(
                    com.mcp.agent.AgentDepth.current(),
                    orchestrator.currentAgentDepth(),
                )
            }
            // 深度上限：与工具面的深度预算（AgentDepth.maxDepth）**同源**，
            // 不再让 core 侧自己拿默认值（core 的 DEFAULT_MAX_DEPTH=1，app 侧是 3，
            // 两处不一致的直接后果是「设置页调到 3，实际只允许 1 层」）。
            maxDepth = { com.mcp.agent.AgentDepth.maxDepth }
            outputJsonSupported = { auth.getBackend() == com.mcp.core.llm.BackendType.OPENAI }
            agentOptionsSupported = { auth.getBackend() == com.mcp.core.llm.BackendType.OPENAI }
            // 团队开关（会话级）：subagent 的 task_id 提示与「没上板」软提醒靠它。
            teamModeOf = { sid -> com.mcp.ChatBridge.isTeamMode(sid) }
            // 同团队成员（含兄弟/堂兄弟/根）：list_agents(scope="team") 用。
            // 判据与 send_message 的 sameTeam 同源（TeamRoot.of 相等）。
            teamPeers = { sid ->
                runCatching {
                    val root = com.mcp.team.TeamRoot.of(sid)
                    val runtime = com.mcp.composition.SubagentRegistry.runtimeOrNull()
                    val children = com.mcp.agent.subagent.ChildSessionIndex.all()
                        .filter { it.childId != sid && com.mcp.team.TeamRoot.of(it.childId) == root }
                        .map { c ->
                            val live = com.mcp.agent.AgentTaskRegistry.list()
                                .firstOrNull { it.sessionId == c.childId }
                            com.mcp.core.subagent.tool.SubagentChildRow(
                                childId = c.childId,
                                parentSessionId = c.parentSessionId,
                                label = c.label.ifBlank { c.childId.take(8) },
                                isLive = runtime?.isRunning(c.childId) == true,
                                progressMessage = live?.progressMessage.orEmpty(),
                            )
                        }
                    // ⚠️ 根（主控）也要列出来：它不在 ChildSessionIndex 里（那是子会话索引），
                    //   所以只列子会话的话，子 Agent 的 list_agents(scope="team") 里
                    //   **看不到主控是谁** —— 而它要给主控回话（send_message 父会话）得知道 id。
                    //   判据：root != sid（自己是根时不重复列自己）。
                    val rootRow = if (root.isNotBlank() && root != sid) {
                        listOf(
                            com.mcp.core.subagent.tool.SubagentChildRow(
                                childId = root,
                                parentSessionId = "",
                                label = "主控",
                                isLive = false,
                                progressMessage = "",
                            )
                        )
                    } else emptyList()
                    children + rootRow
                }.getOrDefault(emptyList())
            }
            // list_agents / agent_status 的目录数据源：**子会话日志索引**，不是 resident。
            // resident 是纯内存的且结算即出册（为了归还并发槽），拿它当存在性判据，
            // 子 Agent 一交卷就会「查不到」——真机事故 85859ff9。
            // 运行性仍问 resident（isRunning），于是 running / done 判得准。
            listChildren = { parentId ->
                // 两个数据源合一下：存在性看子会话索引（落盘，永久），
                // 终态与完整结果看目录（内存 + 落盘）。按子会话 id 对上即可。
                val bySubSession = com.mcp.agent.AgentChildCatalog.listByParent(parentId)
                    .filter { !it.subSessionId.isNullOrBlank() }
                    .associateBy { it.subSessionId!! }
                // 活任务的实时进度：台账里才有（progressMessage 是 @Volatile 字段）。
                // 用 sessionId 对（AgentTask.sessionId 就是子会话 id）。
                val liveBySession = com.mcp.agent.AgentTaskRegistry.listByParent(parentId)
                    .associateBy { it.sessionId ?: it.subSessionId ?: "" }
                com.mcp.agent.subagent.ChildSessionIndex.byParent(parentId).map { c ->
                    val d = bySubSession[c.childId]
                    com.mcp.core.subagent.tool.SubagentChildRow(
                        childId = c.childId,
                        parentSessionId = c.parentSessionId,
                        label = c.label.ifBlank { c.childId.take(8) },
                        isLive = subagentRuntime.isRunning(c.childId),
                        stopReason = d?.stopReason?.wire,
                        summary = d?.lastSummary.orEmpty(),
                        fullResult = d?.fullResult.orEmpty(),
                        failureTrace = d?.failureTrace.orEmpty(),
                        progressMessage = liveBySession[c.childId]?.progressMessage.orEmpty(),
                    )
                }
            }
        }

        // 团队共享任务板：告诉它「这次调用属于哪个团队、我是谁、我是不是根」。
        //
        // **团队 id 一律用根会话 id**（照抄官方 TeamId = root SessionId）：
        // 子 Agent 自己也是一个会话，若拿自己的 id 当团队 id，每个 Agent 都会
        // 拿到一块只属于自己的空板子 —— 那就不叫「共享」了。
        //
        // 根会话怎么找：子会话由 AgentOrchestrator 派出去时会把「父会话 id」挂在
        // ChildSessionIndex 里；这里往上追到没有父为止。追不到（主控会话自己）就
        // 认为调用者就是根。
        com.mcp.team.TeamTaskTools.callerProvider = {
            // 会话身份三级兜底：执行期子任务 → 执行期会话上下文（SessionElement）→ 空。
            //
            // 为什么不能只靠第一个：currentTaskTl 是 ThreadLocal + asContextElement，
            // 而工具协程在 executeFilteredTool 里又套了一层 withContext(SessionElement)，
            // 嵌套切换时它可能读到 null（真机表现：子 Agent 调任务板间歇性 UNAUTHORIZED，
            // 同一个子 Agent 里 claim 失败几次后又能成功）。
            // SessionElement 是同一个 sid 的另一份绑定，专为「跨线程/跨协程」准备，
            // 拿它兜底不需要改动执行链的任何代码。
            val sid = currentAgentSession()
            if (sid.isBlank()) {
                null
            } else {
                val root = runCatching { com.mcp.team.TeamRoot.of(sid) }.getOrDefault(sid)
                // 评审独立性：除了「不是负责人 / 产物作者」，还不能是执行者派生的子会话。
                // 否则 Worker 自己派一个 critic 子 Agent 就能放行自己的产物。
                val parentOf = runCatching {
                    com.mcp.agent.subagent.ChildSessionIndex.all()
                        .associate { it.childId to it.parentSessionId }
                }.getOrDefault(emptyMap())
                fun isDescendant(candidate: String, ancestor: String): Boolean {
                    if (candidate.isBlank() || ancestor.isBlank()) return false
                    var cur = candidate
                    var guard = 0
                    while (cur.isNotBlank() && guard++ < 64) {
                        if (cur == ancestor) return true
                        val parent = parentOf[cur] ?: break
                        if (parent == cur || parent.isBlank()) break
                        cur = parent
                    }
                    return false
                }
                com.mcp.team.TeamTaskTools.Caller(
                    ctx = appContext,
                    teamId = root,
                    callerId = sid,
                    isLead = root == sid,
                    nameOf = { id ->
                        if (id == root) null
                        else com.mcp.agent.subagent.ChildSessionIndex.all()
                            .firstOrNull { it.childId == id }?.label?.takeIf { it.isNotBlank() }
                    },
                    reviewerIndependentOf = { authorId ->
                        // 同一条会话、或互为祖先 / 后代，都不算独立上下文。
                        !isDescendant(sid, authorId) && !isDescendant(authorId, sid)
                    },
                    isReadOnlyReviewer = orchestrator.currentAgentPlanOnly(),
                )
            }
        }

        val runtime = ToolRuntime(
            toolbox, orchestrator, skillManager, catalog, appContext, remoteRegistry, subagentRuntime,
            pluginManager = pluginManager,
            pluginRegistry = pluginRegistry,
        )

        // 长期记忆的其余接线（索引行 provider / MCP 清单 / 本地模型 provider）已统一搬到
        // [ServiceWiring]：那是注入点的**唯一**注册处，且必须早于任何消费方（`App.onCreate` 就调）。
        //
        // 这里曾经写过 `MemoryIndexBinding.provider = {...}`：问题不在实现，而在「注册」这件事
        // 散落在多个初始化路径上——运行时每被 destroy 重建一次就再赋一次值，
        // 而微信 responder / Xposed 通道 / 设置页预览各有自己的一份，加第 6 个注入点时没人提醒你补齐。
        //
        // 记忆库总开关也已在 ServiceWiring 注册为现取函数：偏好变化不需要重新接线，
        // 因此运行时重建不能在这里再留一份 provider 赋值。

        // 插件说明接入系统提示：一行一个启用插件（id + 说明 + 它提供的工具 / 技能 / MCP）。
        //
        // 为什么现在才接：插件工具此前只靠工具 description 自我解释，模型知道「有这个工具」，
        // 但不知道「这三个工具属于同一个插件、要配合用」。插件页支持启停后，提示词还必须
        // 跟着启停走 —— provider 现取正好满足（禁用后下一轮就不再出现）。
        com.mcp.core.prompt.PluginPromptBinding.provider = {
            runCatching { pluginManager.promptSection() }.getOrElse { e ->
                com.mcp.LogStore.w("PLUGIN", "组装插件说明失败: " + e.message)
                ""
            }
        }
        com.mcp.core.prompt.PluginPromptBinding.sectionsProvider = { pluginManager.promptSections() }

        // 会话级工具箱：以本实例的 toolbox 为「base」（技能 / 远程 MCP 工具的唯一注册源），
        // 各会话的可见工具集由SessionToolboxes 按自己的白名单派生。
        // backendProvider：工具回执的方言要跟当前后端走（原生 function calling 后端不能用行式口径），
        // 而后端是用户偏好（AuthPrefs），故由组合根注入读取器。
        SessionToolboxes.bind(runtime) { auth.getBackend() }

        // 本地模型（LiteRT / MNN）的 provider 同样在 [ServiceWiring] 注册（`App.onCreate` 已经跑过）。
        //
        // 这里曾经各写一遍赋值，问题有两个：
        //  1. 运行时被 destroy 后重建（ToolRuntimeHolder.get 会重建）时**再赋一次值**，
        //     而两次赋值的 provider 闭包捕获的是不同实例的 toolbox；
        //  2. 注册与「装配」耦在一起，`Toolbox` 只能在 create() 里拿到，
        //     于是设置页预览这类不建运行时的路径永远看不到本地模型。
        // 现在 ServiceWiring 的 LiteRT provider 用 `toolboxOf()` 在**取实例时**解析工具箱，
        // 两条问题一起消失；本函数只负责把运行时装好（下面 SessionToolboxes.bind / startPolling）。

            // 启动远程 MCP 周期探测（默认 5s）：工具集变化时自动热更新本地注册。
        // 内部会自行创建协程作用域，不阻塞这里；未配置服务器时只是空转，开销可忽略。
        remoteRegistry.startPolling()

        // 预设（极简模式等）：加载内置 + assets 预设，恢复上次选择后热生效。
        // 只在**确实选了预设**时才重扫 toolbox——全量模式下组合根已经注册好了，
        // 再扫一遍只是白白重建全部工具定义（并多跑一次技能重扫）。
        PresetRuntime.bootstrap(appContext)
        PresetRuntime.current?.let { PresetRuntime.apply(appContext, runtime, it) }

        // 事件面包屑：把「子 Agent 起停 / 工具调用前后」广播到每个已启用插件的
        // `<插件根>/.cache/events.jsonl`（插件脚本自己读，不新增工具位、不改插件协议）。
        //
        // 为什么放在 create(...) 末尾、而不是跟着 publishSkillSnapshot 那三处走：
        // 那三处是「技能清单变了」的时机；面包屑是**进程级订阅**（生命周期总线 + 两个工具钩子），
        // 接一次就一直有效。跟着重扫走只会反复摘挂订阅，还把「重扫技能」和「监听事件」耦在一起。
        //
        // pluginRoots 传**现取函数**而不是快照：插件随时可能被启用/禁用，
        // 快照会让事件写进已停用的插件目录，新启用的插件则永远收不到。
        runCatching {
            com.mcp.composition.plugin.PluginEventBreadcrumb.start(
                pluginRoots = { pluginManager.enabledRoots() },
                toolbox = toolbox,
            )
        }.onFailure { e ->
            com.mcp.LogStore.w("PLUGIN", "接线事件面包屑失败（已忽略）: " + e.message)
        }

        return runtime
    }
}

/**
 * 应用级共享的 ToolRuntime 单例。
 *
 * 组合根只组装一次：主聊天（ChatBridge）、微信桥接等渠道统一复用这份
 * Toolbox 与 AgentOrchestrator，不再各自维护注册清单。
 */
object ToolRuntimeHolder {
    @Volatile
    private var cached: ToolRuntime? = null

    /**
     * 取运行时；**已被 destroy 的实例会被丢弃并重建**。
     *
     * 之前的实现只认 `cached != null`：一旦运行时被 destroy（停本地 Web API 服务、会话 Fragment
     * 销毁等路径都会触发 ChatBridge.destroy），后续 get() 仍返回那个「半死」实例，
     * 新会话的浏览器/工具全打在死对象上——这正是「点一下开发者工具/停个服务就崩坏」的根因之一。
     */
    fun get(context: Context, auth: AuthPrefs): ToolRuntime {
        cached?.takeIf { !it.destroyed }?.let { return it }
        return synchronized(this) {
            cached?.takeIf { !it.destroyed }
                ?: ToolRuntimeFactory.create(context, auth).also { cached = it }
        }
    }

    /**
     * 缓存里那份**已建好且未销毁**的运行时；没有则 null（不创建）。
     *
     * 与 [current] 的差别只是「不顺手创建」：组装期（ToolRuntimeFactory.create 中途）不能调
     * [current] —— 那是递归组装。注册表的卸载收尾回调就发生在组装期（discoverAndLoad 里
     * 先 unregisterAll 再注册），它需要知道「该不该广播」，只能问这个不创建版本的。
     */
    internal fun live(): ToolRuntime? = cached?.takeIf { !it.destroyed }

    /** 运行期重扫技能（导入/删除/移动后调用）；未初始化时为空操作。 */
    fun rescanSkills() {
        cached?.rescanSkills()
    }

    /**
     * 运行期重扫插件（导入/删除插件目录后调用）。
     *
     * 与 [rescanSkills] 同理：未初始化时**为空操作**而不是返回失败 ——
     * 此刻不存在「过期的内存态」需要同步，下次 create() 会按目录重新扫描。
     */
    fun rescanPlugins() {
        cached?.rescanPlugins()
    }

    /**
     * 运行期切换插件启用状态（插件页开关调用）；语义见 [ToolRuntime.setPluginEnabled]。
     *
     * 运行时尚未创建时**只落盘**并返回 true —— 与 [setSkillEnabled] 同理：此刻没有
     * 过期的内存态需要同步，下次 create() 会按偏好重新注册。
     */
    fun setPluginEnabled(context: Context, id: String, enabled: Boolean): Boolean {
        val rt = cached?.takeIf { !it.destroyed }
        if (rt != null) return rt.setPluginEnabled(id, enabled)
        com.mcp.composition.plugin.PluginPrefs.setEnabled(context.applicationContext, id, enabled)
        return true
    }

    /**
     * 运行期切换插件里某一项能力的开关（插件详情页小开关调用）。
     *
     * 运行时尚未创建时**只落盘**：此刻没有任何已注册的 def 需要撤，
     * 下次 create() 会按偏好重新装载 —— 与 [setPluginEnabled] 的降级语义一致。
     */
    fun setPluginItemEnabled(
        context: Context,
        id: String,
        kind: com.mcp.composition.plugin.PluginGranular.Kind,
        name: String,
        enabled: Boolean,
    ): Boolean {
        val rt = cached?.takeIf { !it.destroyed }
        if (rt != null) return rt.setPluginItemEnabled(id, kind, name, enabled)
        return com.mcp.composition.plugin.PluginGranular
            .setAllowed(context.applicationContext, id, kind, name, enabled)
    }

    /**
     * 运行期卸载插件（插件页「卸载」调用）。
     *
     * 运行时尚未创建时返回 false 而不是删目录：此时没有插件管理器，
     * 无法判断 id 对应的目录在哪（包名 ≠ 目录名，见 PluginManager.rootOf）。
     * 页面会提示重扫后再试 —— 比按 id 拼路径误删要安全得多。
     */
    fun uninstallPlugin(id: String): Boolean {
        val rt = cached?.takeIf { !it.destroyed } ?: return false
        return rt.uninstallPlugin(id)
    }

    /**
     * 运行期切换技能启用状态（技能页开关调用）；语义见 [ToolRuntime.setSkillEnabled]。
     *
     * 运行时尚未创建时**只落盘**并返回 true：此刻根本不存在「过期的内存态」需要同步，
     * 下次 [ToolRuntimeFactory.create] → discoverAndLoad 会按偏好注册脚本工具。
     * 反过来若这里返回 false，用户拨了开关却什么都没发生 —— 那才是真的「启用了却没生效」。
     */
    fun setSkillEnabled(context: Context, name: String, enabled: Boolean): Boolean {
        val rt = cached?.takeIf { !it.destroyed }
        if (rt != null) return rt.setSkillEnabled(name, enabled)
        com.mcp.core.skill.SkillPreferences.setEnabled(context.applicationContext, name, enabled)
        return true
    }

    /**
     * 取当前已创建的运行时，**不创建**。
     *
     * 给「只想知道现在有没有插件在跑」的只读调用方用（例如插件管理工具）。
     * 之所以不能复用 [get]：那个会顺手把整套运行时建起来（建 PRoot 通道、拉起 MCP 轮询），
     * 一次「列个插件」就把重资源全开出来是不划算的。
     */
    fun current(): ToolRuntime? = cached?.takeIf { !it.destroyed }

    /** 显式释放并清空缓存（App 退出时调用；平时靠 get() 的销毁检测自愈）。 */
    fun reset() {
        synchronized(this) {
            cached?.destroy()
            cached = null
        }
    }
}
