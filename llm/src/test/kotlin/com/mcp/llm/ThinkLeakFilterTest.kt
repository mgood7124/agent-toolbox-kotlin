package com.mcp.llm
    
    import org.junit.Assert.assertEquals
    import org.junit.Test
    
    /**
     * [ThinkLeakFilter] 的回归测试。
     *
     * 背景：小米 mimo 开思考时把思考同时写进 reasoning 字段和 content 正文
     *（content 形如 `<think>…</think>\n52`），抓到的真实报文见 [ThinkLeakFilter] 类注释。
     *
     * 重点钉三件事：
     *  1. 标记被切在任意两帧之间也必须剥干净（流式最容易出错的地方）；
     *  2. 没有标记的正常回复必须**一字不差**地放行，而且**不能扣住等**（否则打字机效果没了）；
     *  3. 只有「可能是 <think 开头」的内容才允许短暂扣留。
     */
    class ThinkLeakFilterTest {
    
        @Test
        fun `整段一次喂入时剥掉思考块只留答案`() {
            val f = ThinkLeakFilter()
            val out = f.feed("<think>We need x ≡ 1 (mod 3)…Answer: 52.</think>\n52") + f.finish()
            assertEquals("\n52", out)
        }
    
        @Test
        fun `开标记被切在帧之间也能剥干净`() {
            val frames = listOf("<thi", "nk>思考", "</thi", "nk>\n52")
            val f = ThinkLeakFilter()
            val sb = StringBuilder()
            for (frame in frames) sb.append(f.feed(frame))
            sb.append(f.finish())
            assertEquals("\n52", sb.toString())
        }
    
        @Test
        fun `闭标记被切在帧之间也能剥干净`() {
            // 开标记同帧到达，闭标记跨三帧——中间不能漏出任何思考文字
            val f = ThinkLeakFilter()
            val sb = StringBuilder()
            sb.append(f.feed("<think>思考中"))
            sb.append(f.feed("</thi"))
            sb.append(f.feed("nk"))
            sb.append(f.feed(">答案"))
            sb.append(f.finish())
            assertEquals("答案", sb.toString())
        }
    
        @Test
        fun `没有标记的正常回复立即放行 不能扣住`() {
            // 关键：第一帧 "你好" 已经不是 <think 的前缀，必须立刻返回，否则打字机效果全丢
            val f = ThinkLeakFilter()
            assertEquals("你好", f.feed("你好"))
            assertEquals("，世界", f.feed("，世界"))
            assertEquals("", f.finish())
        }
    
        @Test
        fun `小于号开头不是标记时立即放行`() {
            val f = ThinkLeakFilter()
            // "<" 单独一帧会被短暂扣留（可能是 <think 的开头），但下一帧确认不是就要吐出来
            assertEquals("", f.feed("<"))
            assertEquals("< b 且 c < d", f.feed(" b 且 c < d"))
            assertEquals("", f.finish())
        }
    
        @Test
        fun `只扣住真正的标记前缀 不丢字`() {
            val f = ThinkLeakFilter()
            assertEquals("", f.feed("<thi"))
            // 确认不是标记：整段（含之前扣住的 "<thi"）原样放行
            assertEquals("<this is not a tag>", f.feed("s is not a tag>"))
            assertEquals("", f.finish())
        }
    
        @Test
        fun `标记大小写不敏感`() {
            val f = ThinkLeakFilter()
            val out = f.feed("<THINK>思考</THINK>正文") + f.finish()
            assertEquals("正文", out)
        }
    
        @Test
        fun `思考块未闭合时由finish丢弃`() {
            // 截断场景：思考块没闭合，扣住的内容确实是思考，不能当正文吐出去
            val f = ThinkLeakFilter()
            assertEquals("", f.feed("<think>还没想完"))
            assertEquals("", f.finish())
        }
    
        @Test
        fun `纯文本被扣住后由finish原样吐出`() {
            // 模型只输出了 "<thi" 就被截断：这是正常文字（不是标记），必须还回去
            val f = ThinkLeakFilter()
            assertEquals("", f.feed("<thi"))
            assertEquals("<thi", f.finish())
        }
    
        @Test
        fun `剥离后后续帧直接放行`() {
            val f = ThinkLeakFilter()
            assertEquals("", f.feed("<think>思考</think>"))
            assertEquals("第一段", f.feed("第一段"))
            assertEquals("第二段", f.feed("第二段"))
            assertEquals("", f.finish())
        }
    }
    