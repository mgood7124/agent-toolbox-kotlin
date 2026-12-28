package com.mcp.deepseek

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 「供应商/模型」展示口径的回归测试。
 *
 * 同名模型可能挂在多个供应商下（deepseek-v4-flash 在商汤与百炼都有），
 * 只显示模型名无法分辨谁是谁，所以展示与**寻址**都按「供应商 + 模型」。
 * 供应商名由 baseUrl 主机名推导，用户可在分组头重命名覆盖。
 */
class ProviderNameTest {

    @Test
    fun `已知供应商给友好名`() {
        assertEquals("商汤", providerNameOfHost("token.sensenova.cn"))
        assertEquals("阿里百炼", providerNameOfHost("dashscope.aliyuncs.com"))
        assertEquals("阿里百炼", providerNameOfHost("bailian.console.aliyun.com"))
        assertEquals("硅基流动", providerNameOfHost("api.siliconflow.cn"))
        assertEquals("火山方舟", providerNameOfHost("ark.cn-beijing.volces.com"))
        assertEquals("OpenRouter", providerNameOfHost("openrouter.ai"))
        assertEquals("DeepSeek", providerNameOfHost("api.deepseek.com"))
        assertEquals("OpenAI", providerNameOfHost("api.openai.com"))
        assertEquals("智谱", providerNameOfHost("open.bigmodel.cn"))
        assertEquals("Anthropic", providerNameOfHost("api.anthropic.com"))
        assertEquals("小米", providerNameOfHost("mimo.example.com"))
    }

    @Test
    fun `未知供应商原样返回主机名`() {
        // 内网 IP / 自建网关：没有友好名，但主机名仍比空串有用，且可被重命名覆盖。
        assertEquals("192.168.152.76", providerNameOfHost("192.168.152.76"))
        assertEquals("gw.example.com", providerNameOfHost("gw.example.com"))
    }

    @Test
    fun `同一供应商的不同端点得到同一个供应商名`() {
        // 官方 / 兼容模式 / 内网代理：域名不同，但都该归到同一个供应商名。
        assertEquals("商汤", providerNameOfHost("token.sensenova.cn"))
        assertEquals("商汤", providerNameOfHost("api.sensenova.cn"))
        assertEquals("阿里百炼", providerNameOfHost("dashscope.aliyuncs.com"))
        assertEquals("阿里百炼", providerNameOfHost("dashscope-intl.aliyuncs.com"))
    }
}
