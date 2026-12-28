package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 跨会话稳定前缀的源码契约（ChatBridge 需要 Android Context，JVM 单测起不来）。
 *
 * 缓存按内容前缀匹配：会话专属的工作目录只要还在首条 system 里，不同会话的
 * system 就会在那一行分叉，后面的 system 全部不能跨会话复用。因此：
 *  1. OpenAI system 组包必须传 workspaceInSystem=false；
 *  2. 真实路径必须改由易变段 `workspace_dir` 送达，每会话只追加一次；
 *  3. 子 Agent 身份段不再写入起始目录（目录在 system 尾部「开始目录」段）。
 */
class StableWorkspacePrefixContractTest {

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

    @Test
    fun `主会话稳定 system 不写工作目录 路径改走易变段`() {
        val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
        assertTrue(
            "composeOpenAiSystemContent 必须传 workspaceInSystem = false",
            bridge.contains("workspaceInSystem = false"),
        )
        assertTrue(
            "真实工作目录必须由易变段送达",
            bridge.contains("VolatilePart(\"workspace_dir\", workspaceContextSection(sid))"),
        )
        assertTrue(
            "易变段要取工作目录上下文",
            bridge.contains("promptComposer.workspaceContext(workspacePath(sid))"),
        )
    }

    @Test
    fun `重启插回易变段不得把当前内容误标为已发送`() {
        val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
        val at = bridge.indexOf("private fun reinsertVolatileFromDiskSlots(")
        assertTrue("应能找到 reinsertVolatileFromDiskSlots", at >= 0)
        val body = bridge.substring(at, minOf(bridge.length, at + 3000))
        // 旧实现 `runCatching { buildOpenAIVolatileContent(sid) }` 会把当前内容写入 sent：
        // 休眠期间变化过的段从此永远不会被追加。必须逐个段核对槽位正文。
        assertTrue("要按段核对槽位正文", body.contains("slotText.contains(p.text)"))
        assertTrue("要写 sent 快照", body.contains("st.sentVolatileParts[p.name] = p.text"))
    }

    @Test
    fun `子 Agent 身份段不再写起始目录`() {
        val orch = src("src/main/java/com/mcp/agent/AgentOrchestrator.kt")
        assertTrue(
            "identityBlock 必须传 workspaceInSystem = false",
            orch.contains("workspaceInSystem = false"),
        )
        assertTrue(
            "身份段不应再传 task.startingDirectory",
            !orch.contains("identityBlock(task.startingDirectory"),
        )
        assertTrue(
            "尾部「开始目录」段仍在（真实目录必须仍然送达模型）",
            orch.contains("开始目录") && orch.contains("task.startingDirectory"),
        )
    }

    @Test
    fun `插件说明顺序不随加载顺序抖动`() {
        val pm = src("src/main/java/com/mcp/composition/plugin/PluginManager.kt")
        assertTrue(
            "插件行按 id 排序（否则缓存前缀与易变段会无故抖动）",
            pm.contains("loaded.values.sortedBy { it.id }"),
        )
        assertTrue(
            "插件提供的工具 / 技能 / MCP 名称也要排序",
            pm.contains("registry.toolNamesFor(bundle.id), denied, PluginGranular.Kind.TOOL,\n            ).sorted()"),
        )
    }

    @Test
    fun `自适应缓存写入等待按前缀缺口调节并参与等待下界`() {
        val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
        assertTrue(
            "必须用 CacheWriteGap 纯函数根据 shortfall64 调等待",
            bridge.contains("com.mcp.core.session.CacheWriteGap.nextExtraMs("),
        )
        assertTrue(
            "等待下界必须加上会话级额外等待",
            bridge.contains("val extra = st.cacheWriteExtraMs.coerceIn("),
        )
        assertTrue(
            "额外等待必须并入 cacheWriteGapMs 的目标",
            bridge.contains("dynamicGapMs(st.lastPromptTokens) + extra - (System.currentTimeMillis() - lastDone)"),
        )
        assertTrue(
            "日志中的 minGapMs 也要反映额外等待",
            bridge.contains("val minGapMs = dynamicGapMs(st.lastPromptTokens) + st.cacheWriteExtraMs"),
        )
        assertTrue(
            "DeepSeek 逆向的连续请求也要走缓存写入下界",
            bridge.contains("if (backend == BackendType.DEEPSEEK_REVERSE) {\n" +
                "            val wait = cacheWriteGapMs(st)"),
        )
    }

    @Test
    fun `工具集与前缀签名必须按会话隔离`() {
        val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
        assertTrue(
            "modelTools 必须接收 sid，不能读全局 currentSessionId",
            bridge.contains("private fun modelTools(sid: String)") &&
                !bridge.contains("SessionToolboxes.forSession(currentSessionId)"),
        )
        assertTrue(
            "最近工具签名必须存进会话态",
            bridge.contains("state(sid)?.cachedModelTools = facing") &&
                bridge.contains("st.cachedModelTools = tools ?: st.cachedModelTools") &&
                bridge.contains("seedOpenAIMessages(sid, st.cachedModelTools)"),
        )
        assertTrue("旧的跨会话单一 lastModelTools 必须删除", !bridge.contains("lastModelTools"))
    }

    @Test
    fun `子 Agent 清单与 PTC SDK 使用同一份排序遮罩后的工具集`() {
        val orch = src("src/main/java/com/mcp/agent/AgentOrchestrator.kt")
        assertTrue(
            "子 Agent 工具清单要先排序再遮日期",
            orch.contains("val stableTools = com.mcp.core.tool.stableToolDescriptions(withAsk.sortedBy { it.name })"),
        )
        assertTrue(
            "modelFacingTools 也来自同一份 stableTools",
            orch.contains("val modelFacingTools = com.mcp.core.tool.stableModelTools(\n            stableTools, ptcActive, includeAgentControls = true,\n        )"),
        )
        assertTrue(
            "toolInventory 必须使用 stableTools",
            orch.contains("val toolInventory = stableTools.joinToString(\"\\n\")"),
        )
        assertTrue(
            "PTC SDK 段也必须使用 stableTools，不能用全局 toolbox.all()",
            orch.contains("tools = stableTools,") && !orch.contains("tools = toolbox.all(),"),
        )
    }

    @Test
    fun `流水单独记录可复用前缀命中`() {
        val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
        assertTrue(
            "流水必须写 cachePrefixReference / cachePrefixHit",
            bridge.contains("put(\"cachePrefixReference\", ref)") &&
                bridge.contains("put(\"cachePrefixHit\", prefixHit)"),
        )
        assertTrue(
            "前缀缺口要留下可查日志",
            bridge.contains("可复用前缀缺口 seq="),
        )
    }

    @Test
    fun `微信 OpenAI 渠道的工具定义也必须稳定化`() {
        val wx = src("src/main/java/com/mcp/wechat/WeixinLlmResponder.kt")
        assertTrue(
            "微信渠道不能直接下发 toolbox.all() 的原始工具顺序/动态描述",
            wx.contains("tools = stableToolDescriptions(") &&
                wx.contains("modelFacingTools(toolbox.all(), ptcActive())"),
        )
    }

    @Test
    fun `工具调用轮思考要随第一张工具卡落盘以便 seed 重放同字节`() {
        val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
        assertTrue(
            "工具卡要保存思考",
            bridge.contains("thinking = reasoning,"),
        )
        assertTrue(
            "调用点要传入本轮思考（第一批首卡）",
            bridge.contains("if (call.callIndex == 0) st.pendingToolReasoning else \"\""),
        )
    }

    @Test
    fun `用户图片路径行要同时进入 live 与 seed 重放的正文`() {
        val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
        assertTrue(
            "非 skill 用户消息的历史正文要作为 OpenAI user 正文",
            bridge.contains("if (skillInjected == null) historyContentForOpenAI = histContent"),
        )
        assertTrue(
            "OpenAIRequest 要优先使用历史正文（含图片路径行）",
            bridge.contains("historyContentForOpenAI ?: finalPromptBase"),
        )
        assertTrue(
            "seed 重放也要把历史末尾的图片路径行还原成 data URL",
            bridge.contains("readImageDataUrl(AttachmentMeta(path = path"),
        )
        assertTrue(
            "图片-only 消息也要写入历史，否则 seed 会丢掉该 user 消息",
            bridge.contains("if ((prompt.isNotBlank() || imageRefs.isNotEmpty() || documentPaths.isNotEmpty()) && !auto)"),
        )
        assertTrue(
            "文档路径要进历史，seed 才能按 FileIdCache 还原稳定 file_id",
            bridge.contains("[文档：\$it]"),
        )
    }

    @Test
    fun `技能命令历史重放要还原为 live 的技能正文`() {
        val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
        assertTrue(
            "seed 用户消息不能直接回放原始 /skill 命令",
            bridge.contains("if (h.isUser) expandStoredSkillCommand(h.content) else h.content"),
        )
        assertTrue(
            "展开只作用于 /skill 命令",
            bridge.contains("if (!text.startsWith(\"/skill \")) return text"),
        )
    }

    @Test
    fun `被拒工具调用也要带 metadata 回传结果`() {
        val bridge = src("src/main/java/com/mcp/ChatBridge.kt")
        assertTrue(
            "被拒调用必须有独立 metadata 台账",
            bridge.contains("val rejectedToolCalls: MutableList<ToolCallData>"),
        )
        assertTrue(
            "OpenAI 续聊批次必须把被拒调用一并发给模型",
            bridge.contains("val batch = (st.pendingToolMeta.values + st.rejectedToolCalls).sortedBy { it.callIndex }"),
        )
        assertTrue(
            "拒绝分支要登记 metadata",
            // 2026-12 起：拒绝分支先 recordRejectedToolHistory（落历史卡 + 返回改名后的
            // storedCall），再 st.rejectedToolCalls.add(storedCall) —— live 批次必须用
            // 改名后的 id，否则 seed 重放对不上。断言跟着现行写法走。
            bridge.contains("st.rejectedToolCalls.add(storedCall)") &&
                bridge.contains("val storedCall = recordRejectedToolHistory("),
        )
    }
}
