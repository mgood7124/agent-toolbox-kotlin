package com.mcp

import com.mcp.llm.ChatMessage

/**
 * seed 重铺后「易变段按原位插回」的**纯逻辑**（无 Android 依赖，可直接 JVM 单测）。
 *
 * ## 背景
 *
 * 重铺（[ChatBridge] 的 seedOpenAIMessages）产出的形状是 `[system] + 历史 + 末尾一份易变段`；
 * 而真实缓冲是「易变段在会话中途被追加过」的形状 —— 真机 oa-29dd552b：
 * `[system, user, 记忆索引, assistant, tool, …]`（索引在下标 2），冷启动首轮甚至是
 * `[system, 记忆索引, user]`。于是**只要发生一次 seed**（进程重启 / 会话态 LRU 淘汰 /
 * 编辑重发 / 删除消息 / file_id 失效），前缀就从第一个易变段的位置断开，后面几万 token 重算。
 * 真机现场 seq 4173→4174：同一份索引（md5 相同）从下标 1 被搬到下标 2 → 该轮 0 命中
 *（10637 token 全价），4175 才恢复。
 *
 * ## 做法
 *
 * [plan] 只在去掉易变段的旧缓冲仍是新缓冲的完整前缀时原位恢复，允许末尾新增历史。
 * 历史真变了（分支切换 / 删除 / 压缩检查点 / 剪枝改过正文）就返回空 —— 调用方退回旧行为
 *（把当前易变段补在末尾）。[apply] 把方案落回缓冲（升序插入：前面插进去的正好把后面的
 * 位置顶回原位）。
 */
internal object VolatileSlotReinsert {

    /** 易变段槽位：首条之后、role=system 且有正文的那些（下标 0 是稳定 system，不算）。 */
    fun isVolatileSlot(index: Int, m: ChatMessage): Boolean =
        index > 0 && m.role == "system" && !m.content.isNullOrBlank()

    /**
     * 算「按原位插回」的方案。
     *
     * @return 需要插回的 (原下标, 消息) 列表（升序）；判据不成立时返回**空列表**
     *   （= 这次 seed 不只是重铺 / 没有易变段 / 缓冲已经对齐，调用方什么都不用做）。
     */
    fun plan(
        oldSurface: List<ChatMessage>,
        rebuilt: List<ChatMessage>,
        compareReasoning: Boolean = true,
    ): List<Pair<Int, ChatMessage>> {
        if (oldSurface.size < 3) return emptyList()
        val slots = ArrayList<Pair<Int, ChatMessage>>()
        for (i in 1 until oldSurface.size) {
            if (isVolatileSlot(i, oldSurface[i])) slots.add(i to oldSurface[i])
        }
        if (slots.isEmpty()) return emptyList()
        val stripped = oldSurface.filterIndexed { i, m -> !isVolatileSlot(i, m) }
        if (stripped.size > rebuilt.size) return emptyList()
        // 重建结果已有 system（包括压缩摘要）时不能再叠一份旧索引。
        if (rebuilt.indices.any { isVolatileSlot(it, rebuilt[it]) }) return emptyList()
        for (i in stripped.indices) {
            if (!sameSurfaceMessage(stripped[i], rebuilt[i], compareReasoning)) return emptyList()
            val oldId = stripped[i].localId
            val newId = rebuilt[i].localId
            if (!oldId.isNullOrBlank() && !newId.isNullOrBlank() && oldId != newId) return emptyList()
        }
        return slots
    }

    /**
     * 把方案落到缓冲上。先整体校验下标（免得插到一半发现越界留下半截状态），再升序插入。
     */
    fun apply(rebuilt: MutableList<ChatMessage>, slots: List<Pair<Int, ChatMessage>>) {
        var size = rebuilt.size
        for (slot in slots) {
            if (slot.first > size) return
            size++
        }
        // ⚠️ 插入点必须是「安全位置」：不能落在 assistant(toolCalls) 与它的 tool 结果之间。
        // 否则就成了楔子 —— DeepSeek 的 /responses 按位置校验 function_call 与
        // function_call_output 必须紧邻，夹一条 system 就 400（出站 repairToolPairing
        // 只能事后把它上提挪走，等于白插：易变段的位置又变了 → 前缀缓存白断）。
        // 真机证据：01:32:36 上提楔入条目=2；01:42:24 易变段按磁盘槽位插回 397,886,1182。
        // 磁盘槽位是「上一次缓冲的下标」，压缩/删除/剪枝后长度变了 → 下标错位 → 正好插进 call 与 tool 之间。
        for (slot in slots) rebuilt.add(safeInsertIndex(rebuilt, slot.first), slot.second)
    }

    /**
     * 把插入点挪到「安全位置」：不在 assistant(toolCalls) 与它那批 tool 结果之间。
     *
     * 判据（与 ResponsesApi.repairToolPairing 的楔子判定同源）：下标 k 处的插入会夹在
     * 某条带 toolCalls 的 assistant 与它之后的 tool 消息之间 → 不安全。
     * 处理：往前挪到那条 assistant 之前（易变段在它之前，前缀缓存断点仍在同一个语义位置）。
     */
    fun safeInsertIndex(list: List<ChatMessage>, index: Int): Int {
        var i = index.coerceIn(0, list.size)
        // 不安全 ⇔ 插入点落在「assistant(toolCalls) 与它那批 tool 结果」之间。
        // 判据：i 处（或紧邻 i 之后）还有属于同一批的 tool 消息，且往前能找到它的 assistant(toolCalls)。
        // 注意：i 恰好在整批 tool 的**末尾之后** 是安全的（call 与 output 已配对完整）。
        if (i < list.size && list[i].role == "tool") {
            // i 处是 tool → 一定在批中间：往前退到那条 assistant(toolCalls) 之前
            while (i > 0 && list[i - 1].role == "tool") i--
            if (i > 0 && list[i - 1].role == "assistant" && !list[i - 1].toolCalls.isNullOrEmpty()) i--
        }
        return i
    }

    /**
     * 在**安全位置**插入一条易变段，并先摘掉缓冲里内容完全相同的旧副本。
     *
     * ## 为什么必须去重（真机事故 oa-314432d3）
     *
     * 「内容没变就一个字都不发」这条判据只在 `sentVolatileParts` 快照对齐时成立。
     * 一旦快照被清掉（seed 重铺 / 压缩 / 降级截断）而内容本身**逐字节没变**，
     * 每轮都会把同一份 4KB 易变段再插一条进缓冲 —— 调用方只判了「末尾那条是否相同」，
     * 而这条一旦不在末尾（用户提问、助手回复都排在它后面），判据就失效了。
     * 结果是请求里出现 `[user, system, assistant, user, system, …]`：同一份「工作目录 /
     * 记忆索引」在历史中间反复出现，模型把它当成对话内容，表现为答非所问。
     *
     * 旧副本摘掉**不会**多付 token：内容逐字节相同，模型看到的信息量一样，
     * 反而少掉每次请求的几千 token。
     *
     * @return 是否真的插入了（内容已在缓冲里且无需挪位时返回 false）。
     */
    /**
     * 易变段该插的位置：**首条 system 之后、第一条对话消息之前**。
     *
     * ## 为什么不能插在末尾（真机 oa-68621acc）
     *
     * 旧实现把易变段追加到缓冲末尾（为了前缀缓存），可缓冲末尾是**历史**：
     * 一旦已经有过提问，`system` 就落在 `user` 后面，请求变成
     * `[user, system, assistant, …]`。模型按 OpenAI 语义把这段「工作目录 / 记忆索引」
     * 当成**用户刚说的话**，于是答非所问 —— 真机现场它自己说出来：
     * 「系统附了一段工作目录与长期记忆的说明，那不是你发的话，我不复述。」
     *
     * 位置固定在这里还有第二个好处：它逐轮稳定。旧实现每轮往后挪，前面整段前缀
     * 因为「多了一条消息」而失配；固定在首条 system 之后，前缀从下标 2 起完全可复用。
     */
    fun volatileSlotIndex(list: List<ChatMessage>): Int {
        if (list.isEmpty() || list[0].role != "system") return 0
        // 固定为「首条 system 之后的第一个位置」，**不跳过**后续 system。
        //
        // 为什么不跳过（真机复测踩到）：`isVolatileSlot` 的定义就是「下标 > 0 且 role=system」，
        // 它认不出「哪条是易变段、哪条是压缩摘要检查点」。若这里尝试跳过「系统头里的其它段」，
        // 插入后易变段自己也会被跳过 → 算出的插入点是它的后一位 → `existing == target`
        // 永不成立 → 每轮摘了重插、每轮作废锚点。
        //
        // 固定位 1 的代价：压缩摘要检查点排在易变段之后（顺序变成 S → 易变段 → 检查点 → 历史）。
        // 这与旧行为（检查点在前）不同，但两者都是合法的 system 序列，
        // 而「位置逐轮稳定 + 不被当成用户发言」是这次必须保住的。
        return 1
    }

    /**
     * 把一段易变段放进缓冲：**首份基线放系统头，之后的变化只追加到末尾、不搬位**。
     *
     * 1. 首份基线放在 [volatileSlotIndex]（首条 system 之后、对话之前）：模型第一轮就把它
     *    读成 system 上下文，而不是夹在 user 与 assistant 之间被当成用户发言
     *    （真机 oa-68621acc）。基线逐轮稳定，缓存从下标 2 起照常复用。
     * 2. 之后每一份变化都追加在缓冲末尾（[safeInsertIndex] 保证不成楔子）：旧消息逐字节
     *    不变，上一轮请求是新一轮请求的完整前缀 → 可复用前缀 100% 命中。
     *    以前「变了就插到下标 1」每变一次就把整段历史往后顶一位，历史越长代价越大。
     *
     * 同一份正文已经在缓冲里就不再发（空增量早退之外的第二道幂等闸）。
     *
     * @return 缓冲是否真的改动（false = 没插也没搬，一个字节都不动）。
     */
    fun emitVolatile(list: MutableList<ChatMessage>, text: String): Boolean {
        if (text.isBlank() || list.isEmpty()) return false
        for (i in list.indices.reversed()) {
            if (isVolatileSlot(i, list[i]) && list[i].content == text) return false
        }
        val hasBaseline = list.indices.any { isVolatileSlot(it, list[it]) }
        if (!hasBaseline) {
            val at = volatileSlotIndex(list).coerceIn(0, list.size)
            list.add(at, ChatMessage(role = "system", content = text))
            return true
        }
        // 已有基线：变化段追加到末尾。末尾若停在 assistant(toolCalls) 上（工具结果还没回填），
        // 必须插到它之前，否则成了 call 与 tool 之间的楔子。
        var at = list.size
        val last = list[at - 1]
        if (last.role == "assistant" && !last.toolCalls.isNullOrEmpty()) at -= 1
        at = safeInsertIndex(list, at)
        list.add(at, ChatMessage(role = "system", content = text))
        return true
    }

    /**
     * 出站清洗：同一份易变段（role=system 且非首条）只保留**最新**一条，其余摘掉。
     *
     * 缓冲里已经堆了多份的会话（旧版本留下的落盘历史，以及任何一次去重判据失效留下的副本）
     * 靠 [emitVolatile] 修不回来 —— 它只在「本轮要发这段」时才运行。这道闸在**每个**请求出口跑，
     * 保证模型看到的不是散落的多份同一段。
     *
     * **只摘重复、不搬位置**：出站快照字节顺序必须与缓冲一致，否则上一轮前缀就断了。
     *
     * 只动出站快照，不回写会话缓冲：缓冲要不要修是调用方的事，这里只是「发出去的那一份」。
     *
     * @return 去掉的条数（0 = 无需清洗）。
     */
    fun dedupeVolatileSlots(list: List<ChatMessage>): Pair<List<ChatMessage>, Int> {
        if (list.size < 3) return list to 0
        val keep = HashSet<Int>()
        val seen = HashMap<String, Int>()
        for (i in 1 until list.size) {
            if (!isVolatileSlot(i, list[i])) continue
            // 同一段正文只留最后一次出现的那份（最新的才是本轮上下文）。
            seen[list[i].content ?: ""] = i
       }
        if (seen.isEmpty()) return list to 0
        keep.addAll(seen.values)
        val out = ArrayList<ChatMessage>(list.size)
        var dropped = 0
        for (i in list.indices) {
            if (isVolatileSlot(i, list[i]) && i !in keep) {
                dropped++
                continue
            }
            out.add(list[i])
        }
        return if (dropped == 0) list to 0 else out to dropped
    }

    /**
     * 两条出站消息在「前缀缓存眼里」是不是同一条。
     *
     * 比较正文、工具参数及附件身份。缺失的本地 id 不能作为换支证据。
     */
    fun sameSurfaceMessage(a: ChatMessage, b: ChatMessage, compareReasoning: Boolean = true): Boolean {
        if (a.role != b.role) return false
        if ((a.content ?: "") != (b.content ?: "")) return false
        if (a.name != b.name) return false
        if (compareReasoning && a.reasoning.orEmpty() != b.reasoning.orEmpty()) return false
        if (a.toolCallId != b.toolCallId) return false
        val ta = a.toolCalls
        val tb = b.toolCalls
        if ((ta == null) != (tb == null)) return false
        if (ta != null && tb != null) {
            if (ta.size != tb.size) return false
            for (i in ta.indices) {
                if (ta[i].id != tb[i].id) return false
                if (ta[i].function.name != tb[i].function.name) return false
                if (ta[i].function.arguments != tb[i].function.arguments) return false
            }
        }
        if (a.imageUrls.orEmpty() != b.imageUrls.orEmpty()) return false
        if (a.documentPaths.orEmpty() != b.documentPaths.orEmpty()) return false
        if (a.documentFileIds.orEmpty() != b.documentFileIds.orEmpty()) return false
        return true
    }
}
