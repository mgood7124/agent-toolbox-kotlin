package com.mcp.core.prompt

    /** 插件提示词的进程级提供者；由 :app 组合根赋值，core 不反向依赖插件实现。 */
    object PluginPromptBinding {
        /** 插件独立提示词段；stable=true 的声明方必须保证 text 逐字节稳定。 */
        data class Section(
            val id: String,
            val order: Int,
            val stable: Boolean,
            val title: String,
            val text: String,
        ) {
            fun block(): PromptBlockId = PromptBlockId(
                id = if (id.startsWith("plugin.")) id else "plugin.$id",
                order = order,
                stable = stable,
                title = title,
                hint = "由插件声明的独立提示词段",
                mode = if (stable) PromptBlockMode.COMMON else PromptBlockMode.VOLATILE,
            )
        }

        /** 由 :app 组合根赋值的旧版 PLUGIN 聚合说明提供者。 */
        @Volatile
        var provider: (() -> String)? = null

        @Volatile
        var sectionsProvider: (() -> List<Section>)? = null

        /** 安全取一次插件说明；任何异常都吞成空串（插件问题不该让整轮对话失败）。 */
        fun current(): String = runCatching { provider?.invoke().orEmpty() }.getOrDefault("")

        /** 是否接上了插件能力（与「暂时没有启用插件」区分，前者才谈得上注入）。 */
        fun isAvailable(): Boolean = provider != null

        fun sections(): List<Section> =
            runCatching { sectionsProvider?.invoke().orEmpty() }.getOrDefault(emptyList())

        /** 按 order 再按 id 排序，保证插件扫描顺序不会导致前缀字节漂移。 */
        fun registeredSections(): List<Pair<PromptBlockId, Section>> = sections()
            .map { it.block() to it }
            .distinctBy { it.first.id }
            .sortedWith(compareBy({ it.first.order }, { it.first.id }))
    }
