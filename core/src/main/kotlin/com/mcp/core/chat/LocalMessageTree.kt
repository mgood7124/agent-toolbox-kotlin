package com.mcp.core.chat
    
    /**
     * 本地线性消息树（OpenAI 兼容后端的本地 id 体系）的**纯逻辑**。
     *
     * 为什么单独抽到 :core：这段判定以前散在 ChatBridge 的六处（追加 / 定稿 / 截断 /
     * 删除 / 补 id / 同步计数器），全是「分支写错 = 静默丢历史」的级别，却没有任何测试
     * 能覆盖——ChatBridge 依赖 Android Context，纯函数化后就能用表驱动测试钉死契约。
     *
     * 两条被这里固化的契约（都出过真实 bug）：
     *
     * 1. **覆盖旧回复只属于 DeepSeek 逆向**。该后端由服务端保留旧分支，本地线性日志只留
     *    最新一版，所以定稿时覆盖最后一条助手消息是对的。OpenAI 兼容后端的「重新生成」
     *    已经由 [truncateBefore] 把锚点连同其后**全删**了；若这里再允许覆盖，当历史末尾
     *    不是 user 消息（PTC 工具轮的「工具卡片」就是非 user）时，新回复会把工具卡片顶掉、
     *    复用它的 id，并把这份残缺历史整盘写回磁盘。
     * 2. **[backfillIds] 只补缺失、不改已有**。旧实现把每条消息的 parentId 无条件改写成
     *    「前一条的 id」，于是磁盘上真实存在的分叉（同一提问下的两条回复）会在每次打开
     *    会话时被拉平成一条链——分支切换器再也出不来，并且被拉平的链还会被写回磁盘。
     */
    object LocalMessageTree {
    
        /**
         * 追加 / 定稿的结果。
         *
         * @param history 应写回会话历史的新列表
         * @param stored 真正入库的那条（可能已带 id / parentId），调用方拿去落盘
         * @param appended 是否是「追加」语义（false = 覆盖了原位那条，调用方需全量重建日志）
         * @param idConsumed 本次是否真的分配过一个新本地 id（调用方据此同步计数器）
         */
        data class WriteResult(
            val history: List<ChatMessage>,
            val stored: ChatMessage,
            val appended: Boolean,
            val idConsumed: Boolean,
        )
    
        /** 补 id 的结果。 */
        data class BackfillResult(
            val history: List<ChatMessage>,
            val changed: Boolean,
        )
    
        /**
         * 该消息是否需要本地合成 id。
         *
         * @param serverOwnsIds 服务端已分配 id 的后端（DeepSeek 逆向）：本地不得越权改写，
         *   否则会把服务端消息树打散；已带 id 的消息同理（它由前端从 message_id 事件回填）。
         */
        fun needsLocalId(serverOwnsIds: Boolean, msg: ChatMessage): Boolean =
            !serverOwnsIds && msg.id.isBlank()

        /**
         * 给工具卡片编号去重：历史上同 id 的工具结果会被上游判定为非法请求。
         * 只改卡片自身的 id，不动消息树 id / 父子链，避免影响编辑重发与分支。
         */
        fun uniqueToolCallId(history: List<ChatMessage>, wanted: String): String {
            if (wanted.isEmpty()) return wanted
            val used = HashSet<String>()
            for (m in history) {
                val id = m.toolCall?.id ?: continue
                if (id.isNotEmpty()) used.add(id)
            }
            if (used.add(wanted)) return wanted
            var n = 2
            while (!used.add(wanted + "-r" + n)) n++
            return wanted + "-r" + n
        }
    
        /** 按本地 id 找下标；找不到 / id 为空返回 -1。 */
        fun indexOfId(history: List<ChatMessage>, messageId: String?): Int {
            if (messageId.isNullOrEmpty()) return -1
            return history.indexOfFirst { it.id == messageId }
        }
    
        /**
         * 截断到锚点消息**之前**（锚点及其之后的全部丢弃）。
         *
         * 这是「重新生成 / 编辑重发」在无服务端状态的后端上的等效实现：服务端实现在锚点消息
         * 的父节点下开一条兄弟分支，本地线性日志没有分支概念，截到锚点前即可保证被丢弃的
         * 那条回复不再进入后续上下文。
         *
         * @return 截断后的历史；**找不到锚点时返回 null**——调用方必须报错退出，不能退化成
         *   「追加到对话末尾」，那会把编辑 / 重生成静默变成一次普通追问。
         */
        fun truncateBefore(history: List<ChatMessage>, messageId: String?): List<ChatMessage>? {
            val idx = indexOfId(history, messageId)
            if (idx < 0) return null
            return history.subList(0, idx).toList()
        }
    
        /** 删除该条**及其之后**的所有消息（与 LocalStore.deleteMessage 的磁盘语义一致）。找不到返回 null。 */
        fun deleteFrom(history: List<ChatMessage>, messageId: String?): List<ChatMessage>? {
            val idx = indexOfId(history, messageId)
            if (idx < 0) return null
            return history.subList(0, idx).toList()
        }
    
        /** 历史中已存在的最大数值 id（0 = 没有）。用于把本地计数器推到历史之后，避免撞车。 */
        fun maxNumericId(history: List<ChatMessage>): Long {
            var max = 0L
            for (m in history) {
                val n = m.id.toLongOrNull() ?: continue
                if (n > max) max = n
            }
            return max
        }
    
        /**
         * 往线性历史追加一条消息，必要时打上本地 id 与父子链。
         *
         * @param nextId 分配新本地 id 的唯一入口（计数器由调用方持有，便于纯函数化与测试）
         */
        fun appendTagged(
            history: List<ChatMessage>,
            msg: ChatMessage,
            serverOwnsIds: Boolean,
            parentOverride: String? = null,
            nextId: () -> String,
        ): WriteResult {
            val needsId = needsLocalId(serverOwnsIds, msg)
            val safeMsg = msg.toolCall?.let { tc ->
                val unique = uniqueToolCallId(history, tc.id)
                if (unique == tc.id) msg else msg.copy(toolCall = tc.copy(id = unique))
            } ?: msg
            val stored = if (needsId) {
                // 父锚点：调用方显式给了就用它，否则接在历史末条之后。
                //
                // 为什么必须支持覆盖：编辑重发 / 重新生成要在**锚点的父**下开兄弟分支
                //（新回复与旧回复同父，分支器才能切）。此前这里无条件取 history.lastOrNull()，
                // 把调用方算好的父锚点整个丢掉 —— 实测把改后提问挂到了被编辑提问的
                // **后续回复**下面（U43 < A36，正确应是 A33），界面上既看不到分支，
                // 原对话也变成一串挂错父的节点。
                safeMsg.copy(
                    id = nextId(),
                    parentId = parentOverride ?: history.lastOrNull()?.id.orEmpty()
                )
            } else {
                safeMsg
            }
            return WriteResult(history + stored, stored, appended = true, idConsumed = needsId)
        }
    
        /**
         * 助手回复**定稿**：重新生成时覆盖原位那条（仅 [allowOverwrite]），否则追加。
         *
         * @param allowOverwrite 是否允许「覆盖最后一条非 user 消息」。调用方应只在
         *   isRegenerating 且服务端拥有消息树（DeepSeek 逆向）时传 true——见类注释的契约 1。
         */
        fun finalizeAssistant(
            history: List<ChatMessage>,
            msg: ChatMessage,
            serverOwnsIds: Boolean,
            allowOverwrite: Boolean,
            parentOverride: String? = null,
            nextId: () -> String,
        ): WriteResult {
            // 覆盖目标只能是**助手正文**消息：工具卡片同样是非 user 消息，
            // 而在 PTC 工具轮里最后一条非 user 消息往往正是工具卡片 ——
            // 覆盖它会把工具卡片顶掉、复用它的 id，工具记录随之从历史与落盘日志里一并消失
            //（与 §4.13 契约 1 同款的破坏）。
            val lastIdx = history.indexOfLast { !it.isUser && it.toolCall == null }
            val overwriteTarget = if (allowOverwrite && lastIdx >= 0 && lastIdx == history.size - 1) {
                history[lastIdx]
            } else {
                null
            }
            if (overwriteTarget == null) return appendTagged(history, msg, serverOwnsIds, parentOverride, nextId)
    
            val needsId = needsLocalId(serverOwnsIds, msg)
            val tagged = if (needsId) {
                msg.copy(id = nextId(), parentId = overwriteTarget.parentId)
            } else {
                msg
            }
            // 沿用被覆盖者的 id：新内容占据树上的同一个位置，换 id 会让已渲染的分支切换器
            // 指向一个不再存在的节点。
            // parentId 只在消息自带为空时继承：服务端已分配 id 的后端（DeepSeek）本地不改写结构，
            // 但空 parentId 继承过来无害，且符合调用点注释的语义。
            val inheritedParent = if (tagged.parentId.isBlank()) overwriteTarget.parentId else tagged.parentId
            val stored = tagged.copy(
                id = if (overwriteTarget.id.isNotBlank()) overwriteTarget.id else tagged.id,
                parentId = inheritedParent,
            )
            val out = history.toMutableList()
            out[lastIdx] = stored
            return WriteResult(out, stored, appended = false, idConsumed = needsId)
        }
    

            /**
                 * 为「重新生成 / 编辑重发」准备新的父锚点：**不删除任何旧内容**，只返回新分支该挂的父 id。
                 *
                 * 语义与 [truncateBefore] 相反：那是「砍掉锚点及其之后」，这是「在锚点的父下再开一支」。
                 * 旧分支原样留在磁盘上，用户可以切回去继续对话；发给模型时由 [pathToLeaf] 只取选中那一支。
                 *
                 * @param messageId 锚点消息（重新生成=被重跑的那条回复；编辑重发=被编辑的那条提问）
                 * @return 新分支要用的 parentId（锚点的父；锚点是根则返回空串）；锚点不存在返回 null
                 */
                fun branchParentOf(history: List<ChatMessage>, messageId: String?): String? {
                    if (messageId.isNullOrEmpty()) return null
                    val anchor = history.firstOrNull { it.id == messageId } ?: return null
                    val pid = anchor.parentId
                    return if (pid.isBlank()) "" else pid
                }
    
                /**
             * 从叶子沿 parentId 回溯到根，返回**这条分支**的完整链（顺序：根 → 叶子）。
             *
             * 用途：给模型构造上下文。本地日志保留全部兄弟分支（重新生成 / 编辑重发都是"开新支"，
             * 旧的留在磁盘上供用户切回），但发给模型的只能是一条链 —— 否则同一提问的两条回答会
             * 同时进入上下文，模型会看到自己"说过两次"。
             *
             * 规则：
             * - leafId 为空 → 取列表末尾那条（全量加载后最近的对话）；
             * - 沿 parentId 向上回溯，遇到不存在的父（旧数据 / 根）即停；
             * - 结果按原列表顺序输出（保持时间序），不是回溯序。
             *
             * @return 该分支链；leafId 找不到时返回空列表（调用方应回退到全量或末尾）。
             */
            fun pathToLeaf(history: List<ChatMessage>, leafId: String?): List<ChatMessage> {
                if (history.isEmpty()) return emptyList()
                val byId = HashMap<String, ChatMessage>(history.size * 2)
                for (m in history) if (m.id.isNotBlank()) byId[m.id] = m
                var cur: ChatMessage? = if (leafId.isNullOrEmpty()) history.lastOrNull()
                    else byId[leafId] ?: return emptyList()
                val picked = HashSet<String>()
                while (cur != null) {
                    if (cur.id.isNotBlank()) {
                        if (!picked.add(cur.id)) break   // 脏数据成环：断开，别死循环
                    }
                    val pid = cur.parentId
                    cur = if (pid.isBlank()) null else byId[pid]
                }
                // 按原顺序输出，保持"用户提问/助手回复"的时间先后
                return history.filter { it.id.isNotBlank() && it.id in picked }
            }
    
            /** 编辑和重生成有精确的截止点。空串表示根之前，绝不能按默认叶子取回旧答案。 */
            fun pathThroughAnchor(history: List<ChatMessage>, anchor: String): List<ChatMessage> {
                if (anchor.isBlank()) return emptyList()
                val path = pathToLeaf(history, anchor)
                require(path.lastOrNull()?.id == anchor) { "分支锚点已失效，请重新选择消息" }
                return path
            }

            /** 从选中链尾只沿唯一孩子前进，不跨分叉，不重复接入脏数据中的环。 */
            fun extendUniqueTail(history: List<ChatMessage>, chain: List<ChatMessage>): List<ChatMessage> {
                var cur = chain.lastOrNull()?.id?.takeIf { it.isNotBlank() } ?: return chain
                val child = HashMap<String, ChatMessage?>()
                for (entry in history) {
                    if (entry.id.isBlank() || entry.parentId.isBlank()) continue
                    val parent = entry.parentId
                    child[parent] = if (child.containsKey(parent)) null else entry
                }
                val seen = chain.mapTo(HashSet()) { it.id }
                val tail = ArrayList<ChatMessage>()
                while (true) {
                    val next = child[cur] ?: break
                    if (!seen.add(next.id)) break
                    tail.add(next)
                    cur = next.id
                }
                return if (tail.isEmpty()) chain else chain + tail
            }

            /**
             * 同一父节点下的兄弟消息（含自身），用于前端「分支 1/2」切换器。
             *
             * @return 兄弟列表（按原列表顺序）；messageId 找不到时返回空列表。
             */
            fun siblingsOf(history: List<ChatMessage>, messageId: String?): List<ChatMessage> {
                if (messageId.isNullOrEmpty()) return emptyList()
                val target = history.firstOrNull { it.id == messageId } ?: return emptyList()
                val pid = target.parentId
                return history.filter { it.isUser == target.isUser && it.parentId == pid }
            }
    
        /**
         * 为缺失 id 的存量历史补齐本地 id 与父子链（**仅本地合成 id 的后端**）。
         *
         * 规则（每条都只处理「缺失 / 不可达」，绝不覆盖已有结构）：
         * - id 为空 → 按 [nextId] 顺次分配；
         * - parentId 为空，或指向的 id 不在本列表内 → 接前一条（首条则留空）；
         * - parentId 指向**列表内已存在**的 id → 原样保留（这就是真实分叉，必须保住）。
         *
         * @return changed = 是否发生改写（true 时调用方需回写磁盘，否则下次加载又退回旧数据）
         */
        fun backfillIds(history: List<ChatMessage>, nextId: () -> String): BackfillResult {
            if (history.isEmpty()) return BackfillResult(history, false)
            // 全量 id 集合：parentId 只要落在集合里就视为「可达」，保留原状。
            val present = HashSet<String>(history.size * 2)
            for (m in history) if (m.id.isNotBlank()) present.add(m.id)
    
            var changed = false
            var prevId = ""
            val out = ArrayList<ChatMessage>(history.size)
            for (m in history) {
                val id = if (m.id.isNotBlank()) m.id else nextId().also { present.add(it) }
                if (id != m.id) changed = true
                // 首条不接任何父；其余只在 parentId 缺失 / 不可达时才接前一条。
                val needParent = prevId.isEmpty() ||
                    m.parentId.isBlank() ||
                    m.parentId !in present
                val parentId = if (needParent) prevId else m.parentId
                if (parentId != m.parentId) changed = true
                out.add(if (id == m.id && parentId == m.parentId) m else m.copy(id = id, parentId = parentId))
                prevId = id
            }
            return BackfillResult(out, changed)
        }
    }
