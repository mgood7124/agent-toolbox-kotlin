package com.mcp.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模型列表解析的形态兼容测试。
 *
 * 只测 [OpenAIModels.parseModelIds] 这个纯函数 —— 网络部分靠真机联调，单测不 mock HTTP。
 * org.json 由 testImplementation("org.json:json") 提供真实实现（见 llm/build.gradle.kts 注释）。
 */
class OpenAIModelsTest {

    @Test
    fun `标准 OpenAI data 数组取 id`() {
        val body = """{"object":"list","data":[{"id":"gpt-4o","object":"model"},{"id":"gpt-4o-mini"}]}"""
        assertEquals(listOf("gpt-4o", "gpt-4o-mini"), OpenAIModels.parseModelIds(body))
    }

    @Test
    fun `data 元素直接是字符串也能取`() {
        val body = """{"data":["qwen-max","qwen-plus"]}"""
        assertEquals(listOf("qwen-max", "qwen-plus"), OpenAIModels.parseModelIds(body))
    }

    @Test
    fun `models 字段兼容`() {
        val body = """{"models":[{"id":"llama3.1:8b"}]}"""
        assertEquals(listOf("llama3.1:8b"), OpenAIModels.parseModelIds(body))
    }

    @Test
    fun `裸数组兼容`() {
        val body = """[{"id":"m1"},{"id":"m2"}]"""
        assertEquals(listOf("m1", "m2"), OpenAIModels.parseModelIds(body))
    }

    @Test
    fun `缺少 id 时回退 name`() {
        val body = """{"data":[{"name":"模型甲"},{"id":""}]}"""
        assertEquals(listOf("模型甲"), OpenAIModels.parseModelIds(body))
    }

    @Test
    fun `去重且保持服务端顺序`() {
        val body = """{"data":[{"id":"b"},{"id":"a"},{"id":"b"}]}"""
        assertEquals(listOf("b", "a"), OpenAIModels.parseModelIds(body))
    }

    @Test
    fun `识别不出的结构返回空列表`() {
        assertTrue(OpenAIModels.parseModelIds("").isEmpty())
        assertTrue(OpenAIModels.parseModelIds("not json").isEmpty())
        assertTrue(OpenAIModels.parseModelIds("""{"foo":1}""").isEmpty())
    }
}
