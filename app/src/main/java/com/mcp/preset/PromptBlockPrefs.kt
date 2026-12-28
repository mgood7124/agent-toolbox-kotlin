package com.mcp.preset

    import android.content.Context
    import com.mcp.core.prompt.PluginPromptBinding
    import com.mcp.core.prompt.PromptBlockConfig
    import com.mcp.core.prompt.PromptBlockId

    /** 提示词分块偏好的持久化。内置段沿用旧 key；插件段统一带 plugin. 命名空间。 */
    object PromptBlockPrefs {
        private const val FILE = "prompt_blocks"
        private const val KEY_ENABLED = "enabled_"
        private const val KEY_TEXT = "text_"

        private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

        /** 内置段 name 是大写旧枚举名；插件段 id 本身是 plugin.xxx，key 即 enabled_plugin.xxx。 */
        private fun storageName(id: PromptBlockId): String = id.name

        fun snapshot(ctx: Context): PromptBlockConfig {
            val p = sp(ctx)
            val enabled = HashMap<PromptBlockId, Boolean>()
            val texts = HashMap<PromptBlockId, String>()
            val blocks = PromptBlockId.BUILT_IN + PluginPromptBinding.registeredSections().map { it.first }
            for (id in blocks.distinctBy { it.id }) {
                enabled[id] = p.getBoolean(KEY_ENABLED + storageName(id), true)
                p.getString(KEY_TEXT + storageName(id), null)?.let { texts[id] = it }
            }
            return PromptBlockConfig(enabled = enabled, texts = texts)
        }

        fun setEnabled(ctx: Context, id: PromptBlockId, value: Boolean) {
            sp(ctx).edit().putBoolean(KEY_ENABLED + storageName(id), value).apply()
        }

        fun clearEnabled(ctx: Context, id: PromptBlockId) {
            sp(ctx).edit().remove(KEY_ENABLED + storageName(id)).apply()
        }

        /** 传 null 表示放弃覆盖、恢复默认生成文本。 */
        fun setText(ctx: Context, id: PromptBlockId, value: String?) {
            val editor = sp(ctx).edit()
            if (value == null) editor.remove(KEY_TEXT + storageName(id))
            else editor.putString(KEY_TEXT + storageName(id), value)
            editor.apply()
        }

        /** 恢复全部默认：清空整个分块偏好文件。 */
        fun reset(ctx: Context) {
            sp(ctx).edit().clear().apply()
        }
    }
