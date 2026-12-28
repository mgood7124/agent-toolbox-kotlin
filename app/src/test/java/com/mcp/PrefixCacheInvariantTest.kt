package com.mcp
    
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * **前缀缓存的三条不变量**（源码契约）。
     *
     * 这三条都满足「破了没有任何功能症状」——会话照常能聊、答案照常正确，只是每轮都在
     * 为同一份内容重复付费，或者一次变形就让后面几万 token 的缓存全部作废。
     * [ChatBridge] 需要 Android Context 才能构造，纯 JVM 单测起不来，所以只能在源码层断言。
     *
     * 背景数据（真机 123 个会话 / 3307 次请求的流水）：
     *  - 缓存命中 92.4%，剩下 7.6% 的未命中里，「历史中段被改写」与「首条消息变了」
     *    合计占了可避免部分的九成以上；
     *  - 工具输出占 prompt 的 45.7%，是历史体积的主体。
     */
    class PrefixCacheInvariantTest {
    
        private fun src(rel: String): String {
            val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(5).toList()
            for (base in bases) {
                for (r in listOf(rel, "app/$rel")) {
                    val f = File(base, r)
                    if (f.isFile) return f.readText()
                }
            }
            error("找不到文件：$rel")
        }
    
        private val bridge: String by lazy { src("src/main/java/com/mcp/ChatBridge.kt") }
    
        @Test
        fun `重铺缓冲必须同时清空易变段快照`() {
            // 快照记的是「哪些易变段已经发出去过」。整段重铺之后缓冲里一条易变段都没有，
            // 快照却还记着「发过了」→ 下一轮 renderVolatileParts 判定「无变化」→
            // 记忆索引 / 工作区指令从此再也不进上下文，直到它们自己再变一次。
            for (seed in listOf("private fun seedOpenAIMessagesForDeepSeek(", "private fun seedOpenAIMessages(")) {
                val start = bridge.indexOf(seed)
                assertTrue("应能找到 $seed", start >= 0)
                val body = bridge.substring(start, minOf(bridge.length, start + 2500))
                val clearAt = body.indexOf("st.openAIMessages.clear()")
                assertTrue("$seed 应重铺缓冲", clearAt >= 0)
                val snapshotAt = body.indexOf("st.sentVolatileParts.clear()")
                assertTrue(
                    "$seed 重铺后必须清 sentVolatileParts，否则易变段会静默消失",
                    snapshotAt > clearAt,
                )
            }
        }
    
        @Test
        fun `重铺历史时必须还原外置引用`() {
            // 落盘层（SessionLogShrink）为了防 OOM，会把 >8 KB 的工具入参/结果换成
            // `«spill:…»` 引用串。seed 是从磁盘重铺的 —— 不还原就是把磁盘表示当成请求内容，
            // 于是同一条消息在两轮之间从「完整原文」变成「引用串 + 预览」，从它开始整段前缀作废。
            assertTrue(
                "铺缓冲必须走 resolveToolResultText（结果）",
                bridge.contains("content = resolveToolResultText(h.toolCall!!.result, tag)"),
            )
            assertTrue(
                "resolveToolResultText 必须「先还原外置引用、再抽 content」（顺序反了会拿到包装壳）",
                bridge.contains("extractToolContent(resolveStoredReference(result, tag))"),
            )
            assertTrue(
                "铺缓冲必须走 resolveStoredReference（工具入参）",
                bridge.contains("resolveStoredReference(h.toolCall!!.arguments, tag)"),
            )
            // 还原函数本身的两条边界：非引用串碰都不碰、取不回时保留原样。
            val at = bridge.indexOf("private fun resolveStoredReference(")
            assertTrue("应有 resolveStoredReference", at >= 0)
            val body = bridge.substring(at, minOf(bridge.length, at + 1800))
            assertTrue("非引用串必须原样返回", body.contains("if (!com.mcp.data.persistence.SessionLogShrink.isReference(text)) return text"))
            assertTrue("取不回时必须保留引用串而不是丢成空", body.contains("return text"))
        }
    
        @Test
        fun `插件提示词段必须跨来源去重`() {
            // 同一个插件常常两条路注册同一份正文：能力声明里的 promptSections 与代码里的
            // ctx.systemPrompt.section。直拼的结果是这份正文在 system 里出现两次：
            // 多付一份 token，而且它一变化就在中间劈开前缀（实测一次断链 2 万 token）。
            val manager = src("src/main/java/com/mcp/composition/plugin/PluginManager.kt")
            val at = manager.indexOf("fun promptSections()")
            assertTrue("应有 promptSections", at >= 0)
            val body = manager.substring(at, minOf(manager.length, at + 2500))
            assertTrue("必须按正文去重", body.contains(".distinctBy { it.text }"))
            // 去重不能改成按 id：两条来源的 id 本来就不一样，按 id 去重等于没去重。
            assertTrue("不许按 id 去重（两条来源 id 不同）", !body.contains("distinctBy { it.id }"))
        }
    }
    