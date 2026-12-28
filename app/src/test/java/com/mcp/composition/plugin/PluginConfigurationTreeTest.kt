package com.mcp.composition.plugin
    
    import org.junit.Assert.assertEquals
    import org.junit.Assert.assertTrue
    import org.junit.Test
    
    class PluginConfigurationTreeTest {
        private fun entry(id: String, config: Map<String, String>, name: String = "pkg/" + id) =
            CordisPatch.PluginEntry(id = id, name = name, config = config)
    
        @Test fun laterLayerReplacesWholeConfigWithoutMerging() {
            val result = PluginConfigurationTree.resolve(listOf(
                PluginLayer.BUILTIN to CordisPatch.Parsed(listOf(entry("a", mapOf("token" to "old", "region" to "cn")))),
                PluginLayer.OVERLAY to CordisPatch.Parsed(listOf(entry("a", mapOf("token" to "new")))),
            ))
            assertEquals(mapOf("token" to "new"), result.patch.entries.single().config)
            assertEquals(listOf(PluginLayer.BUILTIN), result.provenance.single().overriddenLayers)
        }
    
        @Test fun unrelatedEntriesAndFieldsSurviveOverlay() {
            val result = PluginConfigurationTree.resolve(listOf(
                PluginLayer.BUILTIN to CordisPatch.Parsed(listOf(entry("a", mapOf("x" to "1")), entry("b", mapOf("y" to "2")))),
                PluginLayer.USER to CordisPatch.Parsed(listOf(entry("c", mapOf("z" to "3")))),
                PluginLayer.OVERLAY to CordisPatch.Parsed(listOf(entry("a", mapOf("x" to "9")))),
            ))
            assertEquals(listOf("a", "b", "c"), result.patch.entries.map { it.id })
            assertEquals(mapOf("y" to "2"), result.patch.entries[1].config)
            assertEquals(mapOf("z" to "3"), result.patch.entries[2].config)
        }
    
        @Test fun layerOrderIsStableRegardlessOfInputOrder() {
            val low = CordisPatch.Parsed(listOf(entry("a", mapOf("v" to "builtin"))))
            val high = CordisPatch.Parsed(listOf(entry("a", mapOf("v" to "user"))))
            assertEquals("user", PluginConfigurationTree.resolve(listOf(high toLayer PluginLayer.USER, low toLayer PluginLayer.BUILTIN)).patch.entries.single().config["v"])
            assertTrue(PluginConfigurationTree.resolve(listOf(PluginLayer.OVERLAY to CordisPatch.Parsed(emptyList()))).patch.entries.isEmpty())
        }
    
    
        @Test fun compositionPreviewIsStableAndShowsEffectiveValuesAndProblems() {
            val entry = CordisPatch.PluginEntry("a", "pkg/a", mapOf("token" to "new"))
            val bundle = DshBundle("pkg/a", patch = CordisPatch.Parsed(listOf(entry)), issues = listOf("bad.yml"))
            val provenance = mapOf("pkg/a" to listOf(PluginConfigProvenance("a", PluginLayer.OVERLAY, listOf(PluginLayer.BUILTIN), entry.config)))
            val actual = PluginCompositionPreview.render(listOf(bundle), mapOf("pkg/a" to PluginLayer.OVERLAY), provenance, emptyMap(), { true }, { 2 }, { "register failed" })
            val expected = "当前组合　1 个插件\n" +
                "层序：内置 → 用户 → 覆盖（同 id 整段 config 替换）\n\n" +
                "[1] pkg/a\n来源：覆盖　已启用　能力 0　工具 2\n" +
                "- a（来源 覆盖，覆盖 内置）\n  token = new\n问题：bad.yml\n问题：register failed"
            assertEquals(expected, actual)
        }
    
    private infix fun CordisPatch.Parsed.toLayer(layer: PluginLayer) = layer to this
    }
    