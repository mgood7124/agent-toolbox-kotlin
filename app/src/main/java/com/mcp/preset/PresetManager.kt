package com.mcp.preset

import android.content.Context
import com.mcp.LogStore
import com.mcp.serialization.McpJson
import java.io.File

/**
 * 预设注册表：从 `assets/presets/` 目录下的所有 .json 预设文件、与应用私有目录加载预设，
 * 供运行时按 id 查询。
 *
 * 接入方式（见设计文档）：
 * - 应用启动时 [loadFromAssets] 一次；
 * - 用户导入或删除预设后 [loadFromDir] + [register] 热更新；
 * - 主会话组工具与系统提示词时，用当前会话所选预设的 [Preset.allows] 过滤。
 */
object PresetManager {
    /** 默认预设 id（内建「完整模式」）。 */
    private const val DEFAULT_ID = "full"

    /**
     * 插件自带预设的强制前缀。
     *
     * 预设能改系统提示词、改工具白名单 —— 属于「能影响模型行为」的高影响能力。不设前缀，
     * 一个插件就能注册 id 叫 `minimal` 的预设把内建预设**顶掉**，用户以为自己还在极简模式。
     * 与能力声明里 promptSections 的纪律同一条：插件贡献的东西必须带名字来源。
     */
    const val PLUGIN_PREFIX = "plugin."

    private val presets = LinkedHashMap<String, Preset>()

    /** 哪些预设是**插件注册**的（撤销只认这些；诊断也靠它区分来源）。 */
    private val pluginOwned = LinkedHashSet<String>()

    private var defaultId: String = DEFAULT_ID

    /** 从应用 assets/presets 目录加载全部 *.json 预设。 */
    fun loadFromAssets(ctx: Context) {
        runCatching {
            ctx.assets.list("presets")?.forEach { name ->
                if (name.endsWith(".json", ignoreCase = true)) {
                    val text = ctx.assets.open("presets/$name").bufferedReader(Charsets.UTF_8).readText()
                    runCatching { McpJson.decodeFromString<Preset>(text) }.getOrNull()?.let { presets[it.id] = it }
                }
            }
        }
    }

    /**
     * 从用户目录加载预设（导入/在线安装后调用）。
     *
     * 加载时顺手**迁移**工具名：预设里的 allowedTools / denyTools 若写着改过名的旧工具
     * （如 openclaw_weixin_*），会被归一到当前名字并**回写文件**——改名不该要求用户手动改配置。
     * 回写失败不影响加载（内存里已是新名，只是下次启动还会再迁移一次）。
     */
    fun loadFromDir(dir: File) {
        if (!dir.isDirectory) return
        dir.listFiles { f -> f.extension.equals("json", ignoreCase = true) }?.forEach { f ->
            val loaded = runCatching { McpJson.decodeFromString<Preset>(f.readText()) }.getOrNull() ?: return@forEach
            val canonical = loaded.canonicalized()
            presets[canonical.id] = canonical
            if (canonical !== loaded) {
                runCatching { f.writeText(McpJson.encodeToString(canonical)) }
                    .onFailure { LogStore.w("PRESET", "预设工具名迁移回写失败 " + f.name + ": " + it.message) }
            }
        }
    }

    /** 注册/覆盖一个预设（也供代码内置预设使用）。 */
    fun register(p: Preset) { presets[p.id] = p }

    /**
     * 注册一个**插件自带**的预设，并把来源记进 [pluginOwnedIds]。
     *
     * @return false 表示 id 缺少 [PLUGIN_PREFIX] 前缀而**未注册**（调用方据此记一条 issue，
     *         但不该因此让整个插件加载失败 —— 一个越界的预设不值得废掉插件的工具与技能）。
     */
    fun registerPlugin(p: Preset): Boolean {
        if (!p.id.startsWith(PLUGIN_PREFIX)) return false
        presets[p.id] = p
        pluginOwned.add(p.id)
        return true
    }

    /**
     * 撤销一个预设（插件被禁用 / 卸载时调用）。**幂等**：重复调用返回 false，不抛。
     *
     * 只撤「由插件注册」的 id：内建与用户目录预设没有卸载路径，插件也注册不出它们
     * （[registerPlugin] 强制前缀），所以越界调用只当没发生，不会误删内建预设。
     *
     * 被撤的若正是默认预设，回落 [DEFAULT_ID]，避免 default 指向一个不存在的预设。
     * 已经选中它但还没切走的会话由各消费点兜底：它们都走 [get]，取不到就是 null，
     * 语义等同「全量模式」，不会出现「选了一个不存在的预设」的异常路径。
     *
     * @return 是否真的移除了一个预设
     */
    fun unregister(id: String): Boolean {
        if (!pluginOwned.remove(id)) return false
        val removed = presets.remove(id) != null
        if (defaultId == id) defaultId = DEFAULT_ID
        return removed
    }

    /** 该 id 的预设是否来自插件（而非内建 / 用户目录）。 */
    fun isPluginOwned(id: String): Boolean = id in pluginOwned

    /** 当前由插件注册的全部预设 id（诊断用）。 */
    fun pluginOwnedIds(): List<String> = pluginOwned.toList()

    fun get(id: String): Preset? = presets[id]
    fun list(): List<Preset> = presets.values.toList()
    fun names(): List<String> = presets.keys.toList()

    /** 默认预设（空白名单 = 全量工具）。 */
    val default: Preset? get() = presets[defaultId]
    fun setDefault(id: String) { if (presets.containsKey(id)) defaultId = id }
}
