package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * list_files 参数契约的防漂移测试。
 *
 * 背景（两个独立缺陷，同一条链路上）：
 *  1. **schema 缺参数**：`b4611460`（undo_edit 提交）把 `string("path")` 的声明连同代码一起删了，
 *     而 handler 仍在读 `args["path"]`。模型看不到这个参数 → 它永远只会列 filesDir，
 *     「列出 /sdcard/xxx」这类请求全部退化成根目录。
 *  2. **JsonNull 被当成字符串**：读法用 `jsonPrimitive.content`，模型显式写 `"path": null` 时
 *     JsonNull（也是 JsonPrimitive）的 content 是字符串 `"null"`，`?: ""` 永不触发，
 *     于是去解析一个字面量叫 `null` 的目录，报「目录不存在: …/null」。
 */
class ListFilesToolSchemaTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private val fileTools: String by lazy { src("src/main/java/com/mcp/FileTools.kt") }

    /** 截出 list_files 这个 tool 块的源码（到下一个顶层 `fun xxxTool` 或 800 行为界）。 */
    private fun listFilesBlock(): String {
        val at = fileTools.indexOf("tool(\"list_files\")")
        assertTrue("找不到 list_files 声明", at > 0)
        val next = fileTools.indexOf("\nfun ", at)
        val end = if (next > at) next else minOf(fileTools.length, at + 4000)
        return fileTools.substring(at, end)
    }

    @Test
    fun `path 参数必须声明在 schema 里`() {
        val block = listFilesBlock()
        assertTrue(
            "handler 读 args[\"path\"]，schema 却没声明 string(\"path\") —— 模型看不见这个参数",
            block.contains("string(\"path\")"),
        )
    }

    @Test
    fun `path 必须可选并说明回落 filesDir`() {
        val block = listFilesBlock()
        val at = block.indexOf("string(\"path\")")
        assertTrue("找不到 path 声明", at >= 0)
        val decl = block.substring(at, minOf(block.length, at + 300))
        assertTrue("path 必须 required = false（不填即列 filesDir）", decl.contains("required = false"))
    }

    @Test
    fun `读取 path 必须用 contentOrNull 而不是 content`() {
        val block = listFilesBlock()
        assertTrue(
            "读法应容忍 JSON null：contentOrNull 才能让 \"path\": null 回落到 filesDir",
            block.contains("""args["path"]?.jsonPrimitive?.contentOrNull"""),
        )
        assertFalse(
            "content 会把 JsonNull 读成字符串 \"null\"，转去查一个叫 null 的目录",
            block.contains("""args["path"]?.jsonPrimitive?.content ?:"""),
        )
    }
}
