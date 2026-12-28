package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * batch_execute 的 tools 参数契约防漂移测试。
 *
 * 背景：tools 声明为 string（JSON 数组文本），但 handler 里写的是 `args["tools"] as? JsonArray`，
 * 于是两种传法全废：
 *  - 传 JSON 数组文本（声明要求的形态）→ 校验通过，但 `as? JsonArray` 恒为 null → 「tools 参数必须是数组」；
 *  - 传真正的数组 → 校验层先拒：期望类型 string, 实际 array。
 * 结果工具完全不可用。修法：handler 改用 parseToolsArray 做双形态（数组 / 数组文本 / 包一层对象）解析。
 * 本测试锁定该契约，防止有人把 `as? JsonArray` 改回去。
 */
class BatchExecuteToolsParamTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private val batchTools: String by lazy { src("src/main/java/com/mcp/BatchTools.kt") }

    // 禁止退回「只认 JsonArray」的写法：那是 tools 参数永远报错的根因
    @Test
    fun `tools 不再用 as JsonArray 硬转`() {
        assertFalse(
            "tools 不应再用 `as? JsonArray` 硬转（字符串形态会恒为 null）",
            batchTools.contains("val toolsArray = args[\"tools\"] as? JsonArray"),
        )
    }

    // handler 必须走 parseToolsArray 双形态解析
    @Test
    fun `tools 走 parseToolsArray 解析`() {
        assertTrue("缺少 parseToolsArray 调用", batchTools.contains("parseToolsArray(args[\"tools\"])"))
        assertTrue("缺少 parseToolsArray 定义", batchTools.contains("private fun parseToolsArray(el: JsonElement?): JsonArray?"))
    }

    // safeJsonArray 必须同时兼容数组与数组文本
    @Test
    fun `safeJsonArray 兼容数组与字符串两种形态`() {
        val at = batchTools.indexOf("private fun safeJsonArray(el: JsonElement?): JsonArray?")
        assertTrue("找不到 safeJsonArray 定义", at > 0)
        val block = batchTools.substring(at, minOf(batchTools.length, at + 600))
        assertTrue("safeJsonArray 必须直接接受 JsonArray", block.contains("if (el is JsonArray) return el"))
        assertTrue("safeJsonArray 必须解析字符串形态", block.contains("LenientJson.parseToJsonElement(text) as? JsonArray"))
    }

    // arguments / depends_on 同样要容忍字符串形态，否则批量编排照样跑不通
    @Test
    fun `arguments 与 depends_on 走宽松解析`() {
        assertTrue("arguments 应走 safeJsonObject", batchTools.contains("val arguments = safeJsonObject(obj[\"arguments\"])"))
        assertTrue("depends_on 应走 safeJsonArray", batchTools.contains("val dependsOn = safeJsonArray(obj[\"depends_on\"])"))
    }
}
