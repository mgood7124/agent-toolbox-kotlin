package com.mcp
    
    import org.junit.Assert.assertEquals
        import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * 多模态（read_image 会话内看图）**上下文契约**回归测试。
     *
     * 这一轮修的是三个各自独立、但症状都表现为「上下文被图片污染 / 请求结构坏掉」的缺陷：
     *
     *  1. **附图排在本批 tool 之前**：插话与附图都只在「本轮请求快照」里存在，但顺序决定了
     *     结构合法性 —— 分批回传时（openAIRequest 逐批提交），夹在「上一批 tool 结果」与
     *     「下一批 function_call」之间的 user 消息正是 DeepSeek 按**位置**配对判定的楔子，
     *     会被出站修复挪走（图静默消失）或直接 400。
     *  2. **图箱只按 sid 分桶、没有轮次水位**：登记方（工具线程）与排水方（续聊协程）之间
     *     只剩「登记的图总会被下一次续聊排空」这一时序假设。停止 / 放弃续聊 / 上一轮续聊
     *     晚于下一轮提问都会打破它，滞留的图会被下一个不相干的续聊当成本轮附图附上去。
     *  3. **配对修复会误伤本轮自己的附图段**：图只能由 user 消息承载，因此它必然排在本批
     *     全部 tool 之后；修复算法若看不出「这段间隔是本轮协议的一部分」，就会把图挪到调用之前。
     *
     * 为什么不跑真实链路：请求构造横跨 Context、网络与协程调度，app 模块单测也不编译 main
     * 源码（同 AuxRequestIsolationTest / StopDuringPrepareTest 的做法）。这里用源码契约把
     * 三条修法钉死，任何一条被改回去都会立刻失败。
     */
    class MultimodalContextTest {
    
        private fun src(rel: String): String {
            val candidates = listOf(File(rel), File("../app/" + rel), File("../" + rel))
            val f = candidates.firstOrNull { it.exists() }
                ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
            return f.readText().replace("\r\n", "\n")
        }
    
        private val bridge: String by lazy { src("src/main/java/com/mcp/ChatBridge.kt") }
        private val multimodal: String by lazy { src("src/main/java/com/mcp/MultimodalTools.kt") }
        private val responses: String by lazy { src("../llm/src/main/kotlin/com/mcp/llm/ResponsesApi.kt") }
    
        private fun block(from: String, marker: String, len: Int = 1600): String {
            val at = from.indexOf(marker)
            if (at < 0) return ""   // 片段不存在 = 契约不符，交给调用方的断言报出具体原因
            return from.substring(at, minOf(from.length, at + len))
        }
    
        @Test
        fun `附图与插话都在本批 tool 之后发出`() {
            // 两者的位置都是结构要求：插话排在 tool 结果之后（否则调用与结果被拆开），
            // 附图作为请求快照的追加段排在最后（它是 user 消息，无法进 tool 序列）。
            // 插话不再写进缓冲，所以判据是「本轮快照 roundMessages 的拼接点在 tool 写入之后」。
            val cont = block(bridge, "private suspend fun continueOpenAI(", len = 12000)
            val toolWrite = cont.indexOf("role = \"tool\", content = spilled.content")
            // 2026-12 起：插话**追加进缓冲**（不再只进本轮快照）—— 缓冲是历史的投影，
            // 只进快照会让下一轮续聊的缓冲里没有它，live 与 seed 前缀从这条分叉。
            // 位置仍在整批 tool 之后（坐在 assistant(tool_calls) 与 tool 之间会被判坏结构）。
            val steerAppend = cont.indexOf("st.openAIMessages.addAll(roundExtras)")
            val visionAppend = cont.indexOf("val roundMessagesWithVision")
            assertTrue("tool 结果写进缓冲", toolWrite > 0)
            assertTrue("插话在本批 tool 之后追加进缓冲", steerAppend > toolWrite)
            assertTrue("附图作为独立追加段排在最后", visionAppend > 0)
        }
    
        @Test
        fun `图箱按轮次水位排水而不是见者有份`() {
            assertTrue("登记必须带水位", multimodal.contains("fun add(sid: String, dataUrl: String, cursor: Int, callSeq: Long)"))
            assertTrue("排水必须接受水位上界", multimodal.contains("fun drain(sid: String, upto: Int): List<PendingImage>"))
            assertTrue("只附本轮的图", multimodal.contains("entries.filter { it.cursor <= upto }"))
            assertTrue("续聊按会话水位排水", bridge.contains("VisionImageInbox.drain(sid, upto = st.visionCursor)"))
            assertTrue("提问轮开始即写入水位", bridge.contains("st.visionCursor = maxOf(st.visionCursor, st.openAIMessages.size)"))
            // 水位必须在 system 播种之后：播种前缓冲是空的，写进去会让本轮登记的图全部越界被丢弃。
            // 取块长度必须盖住「播种 → 水位赋值」之间的全部代码：中间夹着十几行注释，
            // 4000 字符在注释增补后会截到水位赋值之前，于是这条断言失败但实现其实是对的
            // （本次 Files 上传改造就撞上了）。这里放宽到 8000 并保留 marker 缺失即报错的语义。
            val openAI = block(bridge, "private suspend fun openAIRequest(", len = 8000)
            val seed = openAI.indexOf("st.openAIMessages.add(")
            val cursor = openAI.indexOf("st.visionCursor = maxOf(st.visionCursor, st.openAIMessages.size)")
            assertTrue("水位赋值应在 system 播种之后", seed in 0 until cursor)
        }
    
        @Test
        fun `配对修复不挪走本轮附图段`() {
            assertTrue("修复需识别附图标记", responses.contains("attached_tool"))
            assertTrue("标记字段应有单一事实源常量", responses.contains("VISION_TOOL_FIELD = \"attached_tool\""))
            assertTrue("识别应走该常量而不是写字面量", responses.contains("VISION_TOOL_FIELD_SET.containsMatchIn"))
            val b = block(responses, "val hoistTarget = LinkedHashMap<Int, Int>()")
            assertTrue("带附图标记的调用其后条目不算楔子", b.contains("callId(filtered[i]) !in visionCalls"))
        }
    

        @Test
        fun `插话必须有一个真正消费它的出口`() {
            // 事故：插话写进 inboxNextStep 之后，只有「本轮还要续聊」才会被 claimSteeringInto 带走；
            // 用户在本轮已结束（气泡已渲染、可以点「插入」）时点插入，消息就永远躺在那儿 ——
            // 既不进请求、也不落历史、界面还显示「待插入」。
            // 契约：点「插入」必须真的交付出去（并进本轮 / 发成下一轮），失败必须给出人话原因。
            assertTrue("点插入要触发交付", bridge.contains("return deliverSteer(sid)"))
            assertTrue("生成中插入先排队、由拼请求处领走", bridge.contains("生成中插入，已排队待并入下一次请求"))
            val d = block(bridge, "private fun deliverSteer(sid: String): String {", len = 4000)
            assertTrue("本轮已结束时按「现在就发」交付", d.contains("sendBufferedUserTurn(sid)"))
            assertTrue("文本协议后端如实降级为排队", d.contains("st.inboxNextTurn.addAll(queued)"))
            assertTrue("接收尾未放手的会话时不硬抢", d.contains("上一轮还没收尾，请稍候再插入"))
        }

        @Test
        fun `插话气泡是回执不是预支`() {
            // 气泡只能在这条插话**真的进了这一份请求**之后才发。
            // 现行设计（da768672「领取即发出」）：claimSteeringInto 在把插话写进本轮请求之后
            // 当场发气泡（anchor_attached），气泡进 DOM 的顺序 == 它进请求的顺序 ——
            // 旧断言「claim 只管搬数据」是更早一版（气泡挪到 emitSteerBubbles）的产物，已过时。
            val claim = block(bridge, "private suspend fun claimSteeringInto(", len = 4000)
            assertTrue("claim 领取即发气泡（anchor_attached）", claim.contains("anchor_attached"))
            assertTrue("气泡必须在插话写进请求之后才发", claim.indexOf("anchor_attached") > claim.indexOf("st.inboxNextStep.clear()"))
            // 回执在两支里都紧跟「插话进请求」之后发出：工具续聊轮与提问轮各一处。
            // 切片长度要盖过 continueOpenAI 入口的轮次/epoch 校验与工具消息写入（约 4.2k 字符）。
            val cont = block(bridge, "private suspend fun continueOpenAI(", len = 6000)
            assertTrue("续聊轮在插话进请求之后补气泡", cont.contains("emitSteerBubbles(sid)"))
            val open = block(bridge, "private suspend fun openAIRequest(", len = 4000)
            assertTrue("提问轮同样补气泡", open.indexOf("emitSteerBubbles(sid)") > open.indexOf("st.openAIMessages.addAll(roundExtras)"))
        }
        @Test
        fun `附图标记只由真的发出图的那一段盖`() {
            // 事故：read_image 在工具侧就给自己盖上 attached_to_session / attached_tool，
            // 而这轮若没有可续聊的工具结果，图会被丢弃 —— 信封却说「已附图」，
            // 模型据此下一轮凭空描述图片（多模态污染的直接来源）。
            val tool = block(multimodal, "internal fun withVisionAttachment(raw: String, toolName: String): String {")
            assertTrue("工具侧不再自称已附图", !tool.contains("attached_to_session"))
            assertTrue("盖章由桥侧在请求构造处完成", bridge.contains("visionAttachmentMarks("))
            val open = block(bridge, "val visionStamp = visionAttachmentMarks(")
            assertTrue("只有真的带上图才盖", open.contains("if (visionStamp.stamped)"))
        }

        @Test
        fun `插话快照只领取还挂在队列里的那几句`() {
            // 事故：快照按「缓冲里有没有这句话」领取，于是已经随上一轮请求送达的那句会被
            // 反复领取、反复补气泡；而真正需要回执的（deliverSteer 推进缓冲的那几句）反而
            // 因为队列已摘空而永远拿不到回执。判据必须是「还没交付」= 仍在 step 队列里。
            // 现在两支（提问轮 / 工具续聊轮）统一走 claimSteeringInto，它只从 inboxNextStep 领。
            val open = block(bridge, "private suspend fun openAIRequest(", len = 4000)
            assertTrue("提问轮同一把领取函数", open.contains("claimSteeringInto(st, sid, roundExtras)"))
            val cont = block(bridge, "private suspend fun continueOpenAI(", len = 4000)
            assertTrue("续聊轮同一把领取函数", cont.contains("claimSteeringInto(st, sid, roundExtras)"))
            assertTrue("领取不得读缓冲内容", !bridge.contains("st.inboxNextStep.any { it.text == m.content }"))
        }
        @Test
        fun `插话必须落盘，请求里的那条只能是它的派生副本`() {
            // 事故（真机流水可见）：插话只进请求、不落历史；任何一次 seed（删除消息 / 切回会话 /
            // 池冷重建）都会把它从请求里抹掉，更永远进不了会话记录 —— 请求流水有、oa_msg 没有。
            // 契约：领取时**先落历史 + 落盘**，再写进本轮请求；缓冲不进插话（否则下一轮重放两遍）。
            val claim = block(bridge, "private suspend fun claimSteeringInto(", len = 4000)
            // 落盘时**带上来源**：模型侧它仍是 user 消息，但会话记录据此渲染成折叠回执卡，
            // 而不是一条「用户说过这句话」的气泡（后台回执误显示成用户发言的根因按钮就在这里）。
            assertTrue(
                "领取时走落盘helper（写历史 + append 同处一处）",
                claim.contains("persistSteerAsHistory(sid, st, m.text, tag, m.source)"),
            )
            assertTrue("落盘与进请求同处一把写锁", claim.contains("saveMutex.withLock {"))
            assertTrue("落盘早于进请求", claim.indexOf("persistSteerAsHistory(") < claim.indexOf("into.add("))
            assertTrue("请求里带历史消息 id", claim.contains("localId = stored.id"))
            assertTrue("记下落盘 id 供判重", claim.contains("m.copy(storedMessageId ="))
            val helper = block(bridge, "private suspend fun persistSteerAsHistory(")
            assertTrue(
                "helper 先写历史（并带上来源元数据）",
                helper.contains("ChatMessage(isUser = true, content = text, source = source.name.lowercase())"),
            )
            assertTrue("helper 立即落盘", helper.contains("LocalStore.appendMessage(context, tag, sid, stored)"))
            assertTrue("helper 回传本地 id", helper.contains("emitLocalUserId(sid, stored.id)"))
            // 缓冲只由历史派生：续聊轮不得把插话塞进缓冲（那会绕过历史并在下一轮重放两遍）。
            val cont = block(bridge, "private suspend fun continueOpenAI(", len = 4000)
            assertTrue("续聊轮不把插话写进缓冲", !cont.contains("st.openAIMessages.addAll(roundExtras)"))
            // 停止 / 发送失败窗口由同一条追加路径补偿，且按 storedMessageId 判重，不重复落盘。
            assertTrue("补偿仍走同一条落盘路径", bridge.contains("written.add(persistSteerAsHistory(sid, st, m.text"))
            assertTrue("补偿按落盘 id 判重", bridge.contains("val already = mid != null && synchronized(historyLock) { st.history.any { it.id == mid } }"))
        }

        @Test
        fun `停止之后不再自动发出排队消息`() {
            // 事故：stopStream 收尾仍走 drainNextTurn，用户点了停止，排队的下一条立刻变成新一轮请求，
            // 观感是「停止无效、还在跑」。
            assertTrue("停止要置位抑制标志", bridge.contains("st.suppressAutoDrain = true"))
            assertTrue("收尾按标志跳过自动发送", bridge.contains("if (st.suppressAutoDrain) {"))
        }
        @Test
        fun `附图印章是桥侧的事实而不是工具的意图`() {
            // 工具的返回值里已经没有「已附图」这种断言：图此刻只是登记在箱里，还没进任何请求。
            // 盖章只发生在桥侧拼好带图的请求快照之后，于是「信封说附了图」与「请求里真有图」永远同时成立。
            assertTrue("辅助函数应存在", multimodal.contains("fun withVisionAttachment(raw: String, toolName: String): String"))
            assertTrue("工具分支不再自称已附图", !multimodal.contains("withVisionAttachment(it, \"read_image\")"))
            assertTrue("盖章函数在桥侧", bridge.contains("private fun visionAttachmentMarks("))
            assertTrue("盖章内容带工具名", multimodal.contains("o.put(VISION_ATTACHED_FIELD, toolName)"))
        }
    }
    