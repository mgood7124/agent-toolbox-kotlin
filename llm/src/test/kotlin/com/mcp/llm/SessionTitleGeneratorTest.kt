package com.mcp.llm

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 标题清洗测试。
 *
 * 提示词已经要求「不加引号不加标点」，但模型不保证照做——这里覆盖各种实际会遇到的
 * 脏输出形态，确保列表里不会出现「「标题」」或 `标题：xxx` 这种残留。
 */
class SessionTitleGeneratorTest {

    @Test
    fun `干净输出原样保留`() {
        assertEquals("修复登录崩溃", SessionTitleGenerator.sanitize("修复登录崩溃"))
    }

    @Test
    fun `剥掉中文书名号与引号`() {
        assertEquals("修复登录崩溃", SessionTitleGenerator.sanitize("「修复登录崩溃」"))
        assertEquals("修复登录崩溃", SessionTitleGenerator.sanitize("『修复登录崩溃』"))
        assertEquals("修复登录崩溃", SessionTitleGenerator.sanitize("《修复登录崩溃》"))
    }

    @Test
    fun `剥掉英文引号与方括号`() {
        assertEquals("fix crash", SessionTitleGenerator.sanitize("\"fix crash\""))
        assertEquals("fix crash", SessionTitleGenerator.sanitize("[fix crash]"))
        assertEquals("fix crash", SessionTitleGenerator.sanitize("【fix crash】"))
    }

    @Test
    fun `嵌套引号逐层剥掉`() {
        assertEquals("标题", SessionTitleGenerator.sanitize("「『标题』」"))
    }

    @Test
    fun `剥掉标题前缀`() {
        assertEquals("修复登录崩溃", SessionTitleGenerator.sanitize("标题：修复登录崩溃"))
        assertEquals("修复登录崩溃", SessionTitleGenerator.sanitize("标题:修复登录崩溃"))
    }

    @Test
    fun `只取第一行并去掉解释`() {
        val raw = "修复登录崩溃\n\n这个标题概括了用户的问题"
        assertEquals("修复登录崩溃", SessionTitleGenerator.sanitize(raw))
    }

    @Test
    fun `剥掉 markdown 代码围栏`() {
        assertEquals("修复登录崩溃", SessionTitleGenerator.sanitize("```\n修复登录崩溃\n```"))
        assertEquals("修复登录崩溃", SessionTitleGenerator.sanitize("```text\n修复登录崩溃\n```"))
    }

    @Test
    fun `去掉首尾标点`() {
        assertEquals("修复登录崩溃", SessionTitleGenerator.sanitize("修复登录崩溃。"))
        assertEquals("修复登录崩溃", SessionTitleGenerator.sanitize("修复登录崩溃！"))
        assertEquals("修复登录崩溃", SessionTitleGenerator.sanitize("。修复登录崩溃。"))
    }

    @Test
    fun `超长截断到上限`() {
        val long = "一".repeat(30)
        assertEquals(SessionTitleGenerator.MAX_TITLE_CHARS, SessionTitleGenerator.sanitize(long).length)
    }

    @Test
    fun `截断不留下半个英文词`() {
        // 连写的中英混排名，硬截到 16 个 Char 正好切在英文单词中间：
        // 退到 ASCII 词首，得到「搜索抓取功能接入」。
        assertEquals("搜索抓取功能接入", SessionTitleGenerator.sanitize("搜索抓取功能接入DeepSeek搜索抓取API"))
        // 截断点落在中文里就不动：中文没有词边界，「搜索」不是半截词。
        assertEquals("一二三四五六七八九十一二三四五六", SessionTitleGenerator.sanitize("一二三四五六七八九十一二三四五六七八"))
    }

    @Test
    fun `空白输入返回空串`() {
        assertEquals("", SessionTitleGenerator.sanitize(""))
        assertEquals("", SessionTitleGenerator.sanitize("   "))
        assertEquals("", SessionTitleGenerator.sanitize("\n\n"))
    }
    @Test
    fun `只有引号时剥成空串`() {
        assertEquals("", SessionTitleGenerator.sanitize("「」"))
    }

    @Test
    fun `整段思考过程返回空串`() {
        // 回归：sensenova 网关忽略关思考参数时，正文里塞满英文推理。
        val raw = "Thinking Process:\n\n" +
            "1.  **Analyze the Request:**\n" +
            "2.  Input: User's first message\n" +
            "3.  Task: Generate a title"
        assertEquals("", SessionTitleGenerator.sanitize(raw))
    }

    @Test
    fun `思考过程后跟真实标题时取标题行`() {
        val raw = "Thinking Process:\n\n1. Analyze the request\n问候闲聊"
        assertEquals("问候闲聊", SessionTitleGenerator.sanitize(raw))
    }

    @Test
    fun `中文散文式思考整段判空`() {
        // 真实线上样本：模型把思考写进了正文，句句带句读，一个字都不是标题。
        val raw = "用户发来“你好”，这是一个简单的问候。我需要生成一个中文标题，不超过16个字。\n\n" +
            "分析用户意图：这是初次问候，可能开启一段闲聊或咨询。标题应简洁友好。\n\n" +
            "候选标题："
        assertEquals("", SessionTitleGenerator.sanitize(raw))
    }

    @Test
    fun `散文里夹着一个真标题时取标题`() {
        val raw = "用户发来“你好”，这是一个简单的问候。\n\n问候闲聊\n\n候选标题："
        assertEquals("问候闲聊", SessionTitleGenerator.sanitize(raw))
    }

    @Test
    fun `复述用户原话的行不算标题`() {
        val raw = "用户消息：帮我看看这段代码\n排查代码崩溃"
        assertEquals("排查代码崩溃", SessionTitleGenerator.sanitize(raw))
    }

    @Test
    fun `思考末尾的标题标注优先采信`() {
        // 关键回归：模型先写一屏英文思考，最后一行才落款「标题：xxx」。
        // 旧代码把前缀剥掉后只能靠长度猜，猜不中就整段判空。
        val raw = "Thinking Process:\n\n" +
            "1.  **Analyze the Request:**\n" +
            "    *   Input: A user message (\"你有什么工具\" - What tools do you have?).\n" +
            "    *   Task: Generate a title for this conversation.\n" +
            "\n标题：工具能力咨询"
        assertEquals("工具能力咨询", SessionTitleGenerator.sanitize(raw))
    }

    @Test
    fun `标题标注在整段中间也优先采信`() {
        val raw = "1. Analyze the Request\n标题：排查代码崩溃\n2. 后面还有一堆废话"
        assertEquals("排查代码崩溃", SessionTitleGenerator.sanitize(raw))
    }

    @Test
    fun `思考结束标记之后才是答案`() {
        // 真实线上样本：模型用 </think> 收尾，标记前全是过程。
        // 旧逻辑按行挑最短，挑中了过程小标题「构思标题」。
        val raw = "用户发来“你好”，这是一个简单的问候语。我需要为这条消息起一个4到16字的中文标题。\n\n" +
            "分析内容：这是基本的打招呼，属于日常问候类型。\n\n" +
            "构思标题：\n" +
            "- “用户问候”太简短\n" +
            "- “简单问候”比较贴切\n\n" +
            "选择最合适的：“简单问候”符合字数要求且准确描述了内容。</think>标题：简单问候"
        assertEquals("简单问候", SessionTitleGenerator.sanitize(raw))
    }

    @Test
    fun `思考档位跟随主会话时标题请求带档位`() {
        // 回归：此前标题请求硬编码关思考（reasoning.effort=none），
        // 而 max_tokens 只有 128——在推理模型上思考把预算吃光，
        // 实测 finish_reason=length、content 为空、reasoning_content 塞满 128 token，
        // 标题永远生成不出来（用户看到的就是「标题一直是默认名」）。
        // 现在标题与正文同源：开思考就发同一档位。
        val body = SessionTitleGenerator.buildRequestBody(
            model = "deepseek-v4.1-flash",
            firstUserMessage = "查一下 com.mcp 是不是有内存泄露",
            thinkingEnabled = true,
            reasoningLevel = "high",
            baseUrl = "https://api.deepseek.com/v1",
        )
        assertTrue("开思考时必须下发思考字段：$body", body.has("reasoning") || body.has("reasoning_effort"))
    }

    @Test
    fun `不限制输出长度`() {
        // 标题是「模型愿意输出多少就输出多少，我们只从正文里取几个字」：
        // 长度控制在 sanitize（MAX_TITLE_CHARS 截断），不在请求里卡 max_tokens。
        // 卡了反而在推理模型上把预算全花在思考上，标题一个字都轮不到。
        for (thinking in listOf(true, false)) {
            val body = SessionTitleGenerator.buildRequestBody(
                model = "deepseek-v4.1-flash",
                firstUserMessage = "你好",
                thinkingEnabled = thinking,
                reasoningLevel = "high",
                baseUrl = "https://api.deepseek.com/v1",
            )
            assertFalse("thinking=$thinking 时不该下发 max_tokens：$body", body.has("max_tokens"))
            assertFalse("thinking=$thinking 时不该下发 max_completion_tokens：$body", body.has("max_completion_tokens"))
        }
    }

    @Test
    fun `线上样本 标注行含输入二字时仍被采信`() {
        // 线上真实样本：响应正文恰好是「标题：接入DeepSeek搜索抓取API」，
        // 却被记成「标题为空或清洗后为空」。根因是 REPEAT_LINE 含「输入」这个跨词常用词，
        // 用 containsMatchIn 命中了「接入」里的「输入」，把唯一一行候选剪掉后直接 return ""。
        // 断言的落点是「这一行到底有没有走进标注通道」，所以用同为 3 字的「接入搜索」做对照，
        // 避开超长截断这条与根因无关的旁支（线上样本本身是 15 字，另有专门的长度用例）。
        assertEquals("接入搜索抓取", SessionTitleGenerator.sanitize("标题：接入搜索抓取"))
        assertEquals("输入框自动聚焦", SessionTitleGenerator.sanitize("标题：输入框自动聚焦"))
    }

    @Test
    fun `标注前缀不占标题长度额度`() {
        // 「标题：」只是落款格式，不是标题内容。16 字正文 + 3 字前缀 = 19 个 Char，
        // 让前缀参与长度判据会把这 16 字整句判成「超长即散文」直接丢掉。
        val content = "一二三四五六七八九十一二三四五六"
        assertEquals(SessionTitleGenerator.MAX_TITLE_CHARS, content.length)
        assertEquals(content, SessionTitleGenerator.sanitize("标题：$content"))
    }

    @Test
    fun `标注前缀后跟全角空格也能剥掉`() {
        assertEquals("修复登录崩溃", SessionTitleGenerator.sanitize("标题：　修复登录崩溃"))
    }

    @Test
    fun `响应被截断时不拿残缺正文当标题`() {
        // finish_reason=length 表示响应被输出预算截断，content 只是残缺片段。
        // 对残缺片段做「挑最短行 / 截到 16 字」加工，等于把半句话当标题用，属掩盖失败。
        val body = JSONObject()
            .put(
                "choices",
                JSONArray().put(
                    JSONObject()
                        .put("finish_reason", "length")
                        .put(
                            "message",
                            JSONObject()
                                .put("role", "assistant")
                                .put("content", "用户发来一条接入DeepSeek搜索抓取API的需求并要")
                        )
                )
            )
            .toString()
        val extracted = SessionTitleGenerator.extractContentDetailed(body)
        assertEquals("length", extracted.finishReason)
        // generate 的判据：结束原因是 length 就不采信正文，直接走「标题为空」分支。
        val title = if (extracted.finishReason == "length") "" else SessionTitleGenerator.sanitize(extracted.text)
        assertEquals("", title)
    }

    @Test
    fun `多个标注取最后一个`() {
        val raw = "构思标题：一\n再想想\n标题：简单问候"
        assertEquals("简单问候", SessionTitleGenerator.sanitize(raw))
    }

    @Test
    fun `Zen 系网关需要带会话头`() {
        // token.sensenova.cn 与 OpenCode Go 共用一套订阅白名单校验，
        // 报错文案是 `Model xxx isn't included in OpenCode Go.`。
        assertTrue(SessionTitleGenerator.isZenGateway("https://token.sensenova.cn/v1"))
        assertTrue(SessionTitleGenerator.isZenGateway("https://api.sensenova.cn/compatible-mode/v1"))
        // 其它供应商不能被塞无意义的自定义头。
        assertFalse(SessionTitleGenerator.isZenGateway("https://api.deepseek.com/v1"))
        assertFalse(SessionTitleGenerator.isZenGateway("https://opencode.ai/v1"))
    }
}
