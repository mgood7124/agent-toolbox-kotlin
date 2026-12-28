package com.mcp.composition
    
    import org.junit.Assert.assertEquals
    import org.junit.Test
    import java.io.File
    
    /**
     * 源码级快照：不实例化 Android Context，直接锁住模块装配顺序。
     * tools-order.txt 从改造前的 ToolCatalog 逐行抄录；addAll 行保留工厂名与展开工具名。
     */
    class ToolModuleOrderTest {
        private fun source(relative: String): String {
            val file = listOf(File(relative), File("../app/$relative"))
                .firstOrNull { it.exists() } ?: error("找不到源码：$relative")
            return file.readText()
        }
    
        @Test
        fun `模块装配顺序与改造前快照一致`() {
            val catalog = source("src/main/java/com/mcp/composition/ToolCatalog.kt")
            val actual = Regex("""private val modules.*?listOf\((.*?)\n\s*\)""", RegexOption.DOT_MATCHES_ALL)
                .find(catalog)!!.groupValues[1]
                .let { Regex("""([A-Za-z]+ToolsModule),""").findAll(it).map { m -> m.groupValues[1] }.toList() }
            val expected = source("src/test/resources/tools-order.txt").lineSequence()
                .filter { it.startsWith("module=") }
                .map { it.removePrefix("module=") }
                .toList()
            assertEquals(expected, actual)
        }
    
        @Test
        fun `模块中的注册调用与逐项展开快照一致`() {
            val entries = source("src/test/resources/tools-order.txt").lineSequence()
                .filter { it.startsWith("call=") }
                .map { it.removePrefix("call=").substringBefore(" # 展开:").split("|", limit = 2) }
                .toList()
            for ((module, call) in entries) {
                val text = source("src/main/java/com/mcp/composition/modules/$module.kt")
                assertEquals("$module 中 $call 应且只应出现一次", 1, Regex.escape(call).toRegex().findAll(text).count())
            }
            assertEquals("共 88 条 add/addAll（本地读图工具下线后少 1 条）", 88, entries.size)
        }
    }
    