package com.mcp.llm

import com.mcp.llm.ReasoningEffort.Endpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * reasoning_effort 下发链路的回归测试。
 *
 * 对应修掉的 bug：api.openai.com 上「深度思考」开关完全无效——关闭思考时一个字段都不发，
 * 服务端按自己的默认档思考。判据钉在 [ReasoningEffort.plan]：官方/兼容网关关闭时必须发 none。
 *
 * 同时钉住「不能无条件发 none」：DeepSeek 官方枚举不含 none，OpenRouter 关闭时按既有口径不发送，
 * 否则这次修复会把 ①「开关无效」换成 ②「直接 400」。
 */
class ReasoningEffortTest {

    // ── 存储层归一化 ──────────────────────────────────────────────

    @Test
    fun `合法档位原样保留`() {
        for (v in ReasoningEffort.LEVELS) {
        assertEquals(v, ReasoningEffort.normalizeStored(v))
    }
    }

    @Test
    fun `历史与外部值收敛进合法档`() {
        assertEquals("xhigh", ReasoningEffort.normalizeStored("max"))
        assertEquals("low", ReasoningEffort.normalizeStored("minimal"))
        // none 是「关思考」不是档位，落回默认档
        assertEquals(ReasoningEffort.DEFAULT_LEVEL, ReasoningEffort.normalizeStored("none"))
        assertEquals(ReasoningEffort.DEFAULT_LEVEL, ReasoningEffort.normalizeStored("???"))
        assertEquals(ReasoningEffort.DEFAULT_LEVEL, ReasoningEffort.normalizeStored(null))
        assertEquals(ReasoningEffort.DEFAULT_LEVEL, ReasoningEffort.normalizeStored(""))
    }

    @Test
    fun `归一化容忍大小写与空白`() {
        assertEquals("high", ReasoningEffort.normalizeStored("  HIGH "))
        assertEquals("xhigh", ReasoningEffort.normalizeStored("Max"))
    }

    // ── 端点分类 ────────────────────────────────────────────────

    @Test
    fun `端点分类`() {
        assertEquals(
            Endpoint.OPENAI_OFFICIAL,
            ReasoningEffort.classify("https://api.openai.com/v1", "gpt-5")
        )
        assertEquals(
            Endpoint.OPENROUTER,
            ReasoningEffort.classify("https://openrouter.ai/api/v1", "deepseek/deepseek-chat")
        )
        assertEquals(
            Endpoint.DEEPSEEK_OFFICIAL,
            ReasoningEffort.classify("https://api.deepseek.com/v1", "deepseek-chat")
        )
        // 关键回归：SenseNova 是独立端点，模型名带 deepseek 也不能判成 DeepSeek 官方
        // （否则会多发私有 thinking 对象，直接 400）
        assertEquals(
            Endpoint.SENSENOVA,
            ReasoningEffort.classify("https://api.sensenova.cn/compatible-mode/v1", "deepseek-v4-flash")
        )
        assertEquals(
            Endpoint.COMPAT_GATEWAY,
            ReasoningEffort.classify("http://192.168.1.9:11434/v1", "qwen3")
        )
    }

    @Test
    fun `新端点按baseUrl正确分类`() {
        // mimo：内网端点，按模型名前缀认（baseUrl 是内网 IP，不可枚举）
        assertEquals(Endpoint.MIMO, ReasoningEffort.classify("http://192.168.152.76:8080/v1", "mimo-x-pro-preview"))
        assertEquals(Endpoint.MIMO, ReasoningEffort.classify("http://192.168.152.76:8080/v1", "mimo-x-flash-preview"))
        // Claude：baseUrl 或模型名都能认
        assertEquals(Endpoint.CLAUDE, ReasoningEffort.classify("https://api.anthropic.com/v1", "claude-sonnet-5"))
        assertEquals(Endpoint.CLAUDE, ReasoningEffort.classify("https://gw.example.com/v1", "claude-sonnet-5"))
        // DeepSeek Responses API 与 Chat Completions 是两套协议
        assertEquals(
            Endpoint.RESPONSES_API,
            ReasoningEffort.classify("https://api.deepseek.com/v1/responses", "deepseek-chat"),
        )
        assertEquals(
            Endpoint.DEEPSEEK_OFFICIAL,
            ReasoningEffort.classify("https://api.deepseek.com/v1", "deepseek-chat"),
        )
        // 回归：商汤网关上的 glm 不能被当成 SenseNova（同一 host，口径不同）
        assertEquals(Endpoint.GLM, ReasoningEffort.classify("https://token.sensenova.cn/v1", "glm-5.3"))
        assertEquals(Endpoint.SENSENOVA, ReasoningEffort.classify("https://token.sensenova.cn/v1", "sensenova-6.8-flash"))
    }

    // ── 下发计划：按平台表分发字段形态 ────────────────────────────

    @Test
    fun `DeepSeek官方关思考发thinking-disabled且不发none`() {
        val off = ReasoningEffort.plan(Endpoint.DEEPSEEK_OFFICIAL, false, "high")
        // 该端点枚举只有 low/high，不含 none——发 none 必 400
        assertEquals("disabled", off.thinkingType)
        assertEquals(null, off.topLevelEffort)
        assertEquals(null, off.reasoningObjectEffort)

        val on = ReasoningEffort.plan(Endpoint.DEEPSEEK_OFFICIAL, true, "medium")
        assertEquals("enabled", on.thinkingType)
        // medium 就近降 low（官方枚举没有 medium）
        assertEquals("low", on.topLevelEffort)
    }

    @Test
    fun `Responses与ChatCompletions是两套协议`() {
        // Responses API 用 reasoning 对象；Chat Completions 用 thinking 对象 / 顶层标量
        val resp = ReasoningEffort.plan(Endpoint.RESPONSES_API, false, "high")
        assertEquals("none", resp.reasoningObjectEffort)
        assertEquals(null, resp.thinkingType)

        val chat = ReasoningEffort.plan(Endpoint.DEEPSEEK_OFFICIAL, false, "high")
        assertEquals("disabled", chat.thinkingType)
        assertEquals(null, chat.reasoningObjectEffort)
    }

    @Test
    fun `Responses开启时最高档映射成max`() {
        // 本地配置最高档叫 xhigh，Responses 协议叫 max——不映射会 400
        assertEquals("max", ReasoningEffort.plan(Endpoint.RESPONSES_API, true, "xhigh").reasoningObjectEffort)
        assertEquals("max", ReasoningEffort.plan(Endpoint.RESPONSES_API, true, "max").reasoningObjectEffort)
        assertEquals("low", ReasoningEffort.plan(Endpoint.RESPONSES_API, true, "low").reasoningObjectEffort)
        assertEquals("high", ReasoningEffort.plan(Endpoint.RESPONSES_API, true, "high").reasoningObjectEffort)
    }

    @Test
    fun `百炼与硅基流动关思考只发enable_thinking-false`() {
        for (ep in listOf(Endpoint.QWEN_DASHSCOPE, Endpoint.SILICONFLOW)) {
            val off = ReasoningEffort.plan(ep, false, "high")
            assertEquals("端点 $ep", false, off.enableThinking)
            assertEquals("端点 $ep 不能发 none", null, off.topLevelEffort)
            assertEquals("端点 $ep 不能发 reasoning 对象", null, off.reasoningObjectEffort)

            val on = ReasoningEffort.plan(ep, true, "high")
            assertEquals("端点 $ep", true, on.enableThinking)
        }
    }

    @Test
    fun `Claude关思考发thinking-disabled`() {
        val off = ReasoningEffort.plan(Endpoint.CLAUDE, false, "high")
        assertEquals("disabled", off.thinkingType)
        val on = ReasoningEffort.plan(Endpoint.CLAUDE, true, "high")
        assertEquals("enabled", on.thinkingType)
    }

    @Test
    fun `火山方舟用顶层thinking对象且enabled强制开启`() {
        // 启用表：{"thinking": {"type": "enabled"}}，enabled 强制开启
        val off = ReasoningEffort.plan(Endpoint.VOLC_ARK, false, "high")
        assertEquals("disabled", off.thinkingType)
        assertEquals(null, off.topLevelEffort)
        assertEquals(null, off.reasoningObjectEffort)

        val on = ReasoningEffort.plan(Endpoint.VOLC_ARK, true, "high")
        assertEquals("enabled", on.thinkingType)
        // 不该再往 model 对象里塞 thinking
        assertEquals(null, on.topLevelEffort)
    }

    @Test
    fun `商汤关思考发reasoning对象而非thinking`() {
        // 实测 thinking:{type:disabled} 会把思考塞进 content 正文（泄漏 218 字），
        // 只有 reasoning:{effort:none} 能让正文干净。
        val off = ReasoningEffort.plan(Endpoint.SENSENOVA, false, "high")
        assertEquals("none", off.reasoningObjectEffort)
        assertEquals(null, off.thinkingType)
        assertEquals(null, off.topLevelEffort)

        val on = ReasoningEffort.plan(Endpoint.SENSENOVA, true, "medium")
        // 该网关只认 low/high/max，开思考统一 high
        assertEquals("high", on.reasoningObjectEffort)
    }

    @Test
    fun `GLM只用顶层标量 关思考发low且绝不下发none`() {
        // glm-5.x 对 reasoning_effort=none 直接 400（只认 low/high/max），
        // 而 enable_thinking:false 实测反而让思考变多（rt 267→753），所以干脆不发它。
        val off = ReasoningEffort.plan(Endpoint.GLM, false, "high")
        assertEquals("low", off.topLevelEffort)
        assertEquals(null, off.enableThinking)
        assertEquals(null, off.thinkingType)

        // 开思考发顶层标量；实测 rt: low≈40 / high≈167 / max≈552 确实随档位变化
        val on = ReasoningEffort.plan(Endpoint.GLM, true, "high")
        assertEquals("high", on.topLevelEffort)
        assertEquals(null, on.enableThinking)
        // 最高档要映射成 max（它不认 xhigh）
        assertEquals("max", ReasoningEffort.plan(Endpoint.GLM, true, "xhigh").topLevelEffort)
    }

    @Test
    fun `OpenAI官方与兼容网关与mimo都发顶层标量`() {
        // mimo 实测只认顶层标量：reasoning:{effort} 对象形态被忽略，完全不思考
        for (ep in listOf(Endpoint.OPENAI_OFFICIAL, Endpoint.COMPAT_GATEWAY, Endpoint.MIMO)) {
            val off = ReasoningEffort.plan(ep, false, "high")
            assertEquals("端点 $ep", "none", off.topLevelEffort)
            assertEquals("端点 $ep", null, off.reasoningObjectEffort)

            val on = ReasoningEffort.plan(ep, true, "high")
            assertEquals("端点 $ep", "high", on.topLevelEffort)
        }
    }

    @Test
    fun `OpenRouter关思考不发字段 开启时发对象`() {
        val off = ReasoningEffort.plan(Endpoint.OPENROUTER, false, "high")
        assertTrue(off.isEmpty)
        val on = ReasoningEffort.plan(Endpoint.OPENROUTER, true, "medium")
        assertEquals("medium", on.reasoningObjectEffort)
    }

    @Test
    fun `开思考时档位同样做归一化`() {
        // 存量配置里的 max 在下发前要收敛成 xhigh，不能把非法值打到服务端
        assertEquals("xhigh", ReasoningEffort.plan(Endpoint.COMPAT_GATEWAY, true, "max").topLevelEffort)
        assertEquals("low", ReasoningEffort.plan(Endpoint.COMPAT_GATEWAY, true, "minimal").topLevelEffort)
        assertEquals("high", ReasoningEffort.plan(Endpoint.COMPAT_GATEWAY, true, "HIGH").topLevelEffort)
    }

    @Test
    fun `降级第一级 退到最通用的顶层标量none`() {
        // 端点专属写法被拒后，先退到 reasoning_effort:"none"（跨供应商覆盖面最广）
        for (ep in Endpoint.values()) {
            val plan = ReasoningEffort.plan(ep, thinkingEnabled = false, storedLevel = "high", forceUniversal = true)
            assertEquals("端点 $ep 兜底必须发 none", "none", plan.topLevelEffort)
            assertEquals("端点 $ep 兜底不应再发专属字段", null, plan.reasoningObjectEffort)
            assertEquals("端点 $ep 兜底不应再发 thinking", null, plan.thinkingType)
            assertEquals("端点 $ep 兜底不应再发 enable_thinking", null, plan.enableThinking)
        }
    }

    @Test
    fun `降级第一级时开思考不发字段交给服务端默认`() {
        // 开思考没有跨平台通用取值，硬发反而可能 400；交给服务端默认思考即可。
        val plan = ReasoningEffort.plan(Endpoint.MIMO, thinkingEnabled = true, storedLevel = "high", forceUniversal = true)
        assertTrue(plan.isEmpty)
    }

    @Test
    fun `降级第二级 完全不发思考字段`() {
        // 连通用写法都被拒 → 任何字段都不发，否则每轮都是 400。
        for (ep in Endpoint.values()) {
            for (thinking in listOf(true, false)) {
                val plan = ReasoningEffort.plan(ep, thinking, "high", suppressAll = true)
                assertTrue("端点 $ep thinking=$thinking 应完全不发", plan.isEmpty)
            }
        }
    }

    @Test
    fun `suppressAll优先于forceUniversal`() {
        val plan = ReasoningEffort.plan(
            Endpoint.COMPAT_GATEWAY, false, "high", forceUniversal = true, suppressAll = true,
        )
        assertTrue(plan.isEmpty)
    }
    // ── 400 降级判据 ─────────────────────────────────────────────

    @Test
    fun `识别服务端拒绝取值`() {
        assertTrue(
            ReasoningEffort.isUnsupportedEffortError(
                "field ReasoningEffort invalid, should be one of: low, medium, high"
        )
        )
        assertTrue(
            ReasoningEffort.isUnsupportedEffortError(
                "Unsupported value: 'none' is not supported with this model."
        )
        )
    }

    @Test
    fun `不把无关错误误判成取值问题`() {
        assertFalse(ReasoningEffort.isUnsupportedEffortError("Incorrect API key provided"))
        assertFalse(ReasoningEffort.isUnsupportedEffortError("rate limit exceeded"))
        // 提到 reasoning_effort 但不是拒绝取值，不该触发降级
        assertFalse(
            ReasoningEffort.isUnsupportedEffortError("reasoning_effort is billed separately")
        )
        assertFalse(ReasoningEffort.isUnsupportedEffortError(null))
    }
}
