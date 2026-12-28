package com.mcp.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 润色输出的解析契约。
 *
 * 这条链路最容易出的不是「网络挂了」，而是**模型没按格式回**：加了寒暄、套了代码围栏、
 * tags 写成字符串、content 缺字段。这些都必须落在「拿到可用结果」或「安全退回原文」两端，
 * 绝不能把模型的话术混进用户记忆。
 */
class MemoryPolishTest {

    @Test
    fun `标准 JSON 被完整解析`() {
        val raw = """{"title":"构建命令","content":"用 gradlew assembleDebug 打包","tags":["构建","gradle"]}"""
        val r = parsePolishOutput(raw, "原文");
        assertEquals("构建命令", r.title);
        assertEquals("用 gradlew assembleDebug 打包", r.content);
        assertEquals(listOf("构建", "gradle"), r.tags);
    }

    @Test
    fun `代码围栏与前后寒暄被剥掉`() {
        val raw = "好的，我来帮你优化：\n```json\n{\"title\":\"部署\",\"content\":\"k8s 滚动发布\",\"tags\":[\"运维\"]}\n```\n希望有帮助！"
        val r = parsePolishOutput(raw, "原文");
        assertEquals("部署", r.title);
        assertEquals("k8s 滚动发布", r.content);
    }

    @Test
    fun `无法解析时退回原文而不是空正文`() {
        val r = parsePolishOutput("抱歉，我无法处理这个请求。", "用户写的原文");
        assertEquals("用户写的原文", r.content);
        assertEquals("", r.title);
    }

    @Test
    fun `content 为空也算不可用`() {
        val r = parsePolishOutput("{\"title\":\"x\",\"content\":\"  \"}", "原文");
        assertEquals("原文", r.content);
    }

    @Test
    fun `标题被截到 40 字，标签归一化`() {
        val long = "标".repeat(80);
        val raw = "{\"title\":\"" + long + "\",\"content\":\"正文\",\"tags\":[\" #标签A \",\"\",\"标签B\"]}"
        val r = parsePolishOutput(raw, "原文");
        assertEquals(40, r.title.length);
        assertTrue(r.tags.contains("标签A"));
        assertTrue(r.tags.contains("标签B"));
    }
}
