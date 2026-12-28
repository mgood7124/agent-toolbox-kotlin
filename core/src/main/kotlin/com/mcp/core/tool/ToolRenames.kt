package com.mcp.core.tool

/**
 * 工具改名映射表（**单一事实源**）。
 *
 * 为什么需要：改工具名会让**用户已有的配置**失效——最典型的是预设的 allowedTools
 * 白名单：里面写着旧名，改名后白名单匹配不到任何工具，那个工具就凭空消失了
 * （用户看到的是「我明明允许了它，怎么不见了」）。
 *
 * 现在的映射：
 *  - `openclaw_weixin_*` → `weixin_*`：微信工具不再把上游实现名（openclaw）暴露给模型。
 *
 * 用法：判定前把**两侧**都归一（见 `com.mcp.preset.Preset.allows`），
 * 加载用户预设时也归一并回写（让设置页显示的是新名）。
 */
object ToolRenames {

    /** 旧名 → 新名。键是**完整旧名**，值是完整新名。 */
    private val EXACT: Map<String, String> = emptyMap()

    /** 前缀级映射：旧前缀 → 新前缀。 */
    private val PREFIXES: List<Pair<String, String>> = listOf(
        "openclaw_weixin_" to "weixin_",
    )

    /**
     * 把工具名归一到**当前**的名字（未知名字原样返回）。
     *
     * 归一是幂等的：对新名再调一次不会变形。
     */
    fun canonical(name: String): String {
        EXACT[name]?.let { return it }
        for ((oldPrefix, newPrefix) in PREFIXES) {
            if (name.startsWith(oldPrefix)) {
                return newPrefix + name.removePrefix(oldPrefix)
            }
        }
        return name
    }

    /**
     * 列出某个**当前**工具名对应的旧名候选（把改名前存下的用户配置迁移过来用）。
     *
     * 场景：用户在改名前把 `openclaw_weixin_send_text` 显式关掉了（配置里存的是旧名），
     * 改名后只按新名查 → 旧配置成孤儿 → 工具被静默重新启用（用户当初的显式禁用被抹掉）。
     * 预设白名单靠 [canonical] 归一即可，逐工具开关这种「按名字存偏好」的地方必须走这里。
     */
    fun legacyNames(name: String): List<String> {
        val out = LinkedHashSet<String>()
        for ((old, new) in EXACT) if (new == name) out.add(old)
        for ((oldPrefix, newPrefix) in PREFIXES) {
            if (name.startsWith(newPrefix)) out.add(oldPrefix + name.removePrefix(newPrefix))
        }
        return out.toList()
    }

    /** 归一一个名字列表（去重、保序）。 */
    fun canonicalAll(names: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (n in names) out.add(canonical(n))
        return out.toList()
    }
}
