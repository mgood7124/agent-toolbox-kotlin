package com.mcp.composition.plugin
    
    /** The three patch layers, ordered from lowest to highest priority. */
    enum class PluginLayer(val displayName: String) { BUILTIN("内置"), USER("用户"), OVERLAY("覆盖") }
    
    data class PluginConfigProvenance(
        val entryId: String,
        val source: PluginLayer,
        val overriddenLayers: List<PluginLayer> = emptyList(),
        val config: Map<String, String> = emptyMap(),
    )
    
    data class PluginComposition(
        val patch: CordisPatch.Parsed,
        val provenance: List<PluginConfigProvenance>,
        val warnings: List<String> = emptyList(),
    )
    
    /** Pure patch resolver: an id in a later layer replaces the whole entry, including config. */
    object PluginConfigurationTree {
        fun resolve(layers: List<Pair<PluginLayer, CordisPatch.Parsed>>): PluginComposition {
            val entries = LinkedHashMap<String, CordisPatch.PluginEntry>()
            val sources = LinkedHashMap<String, PluginLayer>()
            val overridden = LinkedHashMap<String, MutableList<PluginLayer>>()
            val warnings = mutableListOf<String>()
            for ((layer, parsed) in layers.sortedBy { it.first.ordinal }) {
                warnings.addAll(parsed.warnings.map { layer.displayName + "层：" + it })
                for (entry in parsed.entries) {
                    sources[entry.id]?.let { overridden.getOrPut(entry.id) { mutableListOf() }.add(it) }
                    entries[entry.id] = entry // deliberately no map merging or per-field fallback
                    sources[entry.id] = layer
                }
            }
            return PluginComposition(
                CordisPatch.Parsed(entries.values.toList()),
                entries.keys.map { id ->
                    PluginConfigProvenance(id, sources.getValue(id), overridden[id] ?: emptyList(), entries.getValue(id).config)
                },
                warnings,
            )
        }
    
        fun overlayFor(bundle: DshBundle, texts: List<String>): PluginComposition {
            val layers = mutableListOf(PluginLayer.USER to bundle.patch)
            layers.addAll(texts.map { PluginLayer.OVERLAY to CordisPatch.parse(it) })
            return resolve(layers)
        }
    }
    

    /** Stable, UI-independent dump used by both the read-only page and snapshot tests. */
    object PluginCompositionPreview {
        fun render(
            bundles: List<DshBundle>,
            sources: Map<String, PluginLayer>,
            provenance: Map<String, List<PluginConfigProvenance>>,
            compositionWarnings: Map<String, List<String>>,
            enabled: (String) -> Boolean,
            toolCount: (String) -> Int,
            registryError: (String) -> String?,
        ): String = buildString {
            appendLine("当前组合　" + bundles.size + " 个插件")
            appendLine("层序：内置 → 用户 → 覆盖（同 id 整段 config 替换）")
            bundles.forEachIndexed { index, bundle ->
                val source = sources[bundle.id] ?: PluginLayer.USER
                appendLine()
                appendLine("[" + (index + 1) + "] " + bundle.id)
                appendLine("来源：" + source.displayName + "　" + (if (enabled(bundle.id)) "已启用" else "未启用") +
                    "　能力 " + bundle.capabilities.size + "　工具 " + toolCount(bundle.id))
                if (bundle.patch.entries.isEmpty()) appendLine("config：（无）")
                bundle.patch.entries.forEach { entry ->
                    val p = provenance[bundle.id]?.firstOrNull { it.entryId == entry.id }
                    val replaced = p?.overriddenLayers?.takeIf { it.isNotEmpty() }?.joinToString("、") { it.displayName } ?: "无"
                    appendLine("- " + entry.id + "（来源 " + (p?.source?.displayName ?: source.displayName) + "，覆盖 " + replaced + "）")
                    if (entry.config.isEmpty()) appendLine("  config = {}（整段替换后无字段）")
                    else entry.config.forEach { (key, value) -> appendLine("  " + key + " = " + value) }
                }
                (bundle.issues + compositionWarnings[bundle.id].orEmpty() + listOfNotNull(registryError(bundle.id)))
                    .forEach { appendLine("问题：" + it) }
            }
        }.trimEnd()
    }
    