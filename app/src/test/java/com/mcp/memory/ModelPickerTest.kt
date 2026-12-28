package com.mcp.memory

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 模型选择项「来源」文案的契约。
 *
 * 需求原话：「url 不要 https://，要 OpenAI 档案的名称，没有就是简简单单的域名」。
 * 这几个断言就是把那句话钉成规则：scheme / www / 路径 / 端口 一律不出现在选项里。
 */
class ModelPickerTest {

    @Test
    fun `去掉 scheme 只留域名`() {
        assertEquals("api.deepseek.com", ModelPicker.hostLabel("https://api.deepseek.com"));
    }

    @Test
    fun `去掉 www 与路径`() {
        assertEquals("195459.xyz", ModelPicker.hostLabel("https://www.195459.xyz/v1"));
        assertEquals("token.sensenova.cn", ModelPicker.hostLabel("https://token.sensenova.cn/v1"));
    }

    @Test
    fun `保留本地端口信息之外的域名`() {
        assertEquals("127.0.0.1", ModelPicker.hostLabel("http://127.0.0.1:11434/v1"));
    }

    @Test
    fun `无 scheme 也能解析，空地址给占位`() {
        assertEquals("example.com", ModelPicker.hostLabel("example.com/v1"));
        assertEquals("未设置地址", ModelPicker.hostLabel(""));
    }
}
