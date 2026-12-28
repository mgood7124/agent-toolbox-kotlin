package com.mcp.core.chat

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 可由不同 LLM 后端和本地缓存共享的会话摘要。
 * 后端适配层负责把远端 DTO 映射为该模型，数据层不依赖具体协议。
 */
@Serializable
data class ChatSession(
    val id: String,
    val title: String = "",
    val pinned: Boolean = false,
    @SerialName("updated_at")
    val updatedAt: Double = 0.0,
    @SerialName("current_message_id")
    val currentMessageId: String? = null,
    // 会话级上下文窗口快照（创建/打开时由 active OpenAI profile 锁定）。
    // 截断/压缩阈值读此而非全局 active profile，避免切换 OpenAI 配置档案改变阈值
    // 导致已加载历史被按新（更小）窗口重砍（表现为「切换档案后消息被吞」）。
    // 旧会话缺字段→默认空/0，ChatBridge 在 openWindow 时锁定为当时 active profile 的窗口（进程内，不落盘）。
    @SerialName("model")
    val model: String = "",
    /**
     * 窗口级模型所属**档案 id**（供应商 + 模型 的唯一寻址键）。
     *
     * 为什么不能只存模型名：同一个模型名可能挂在多个供应商下
     *（如 `deepseek-v4-flash` 在商汤网关与百炼上都有），只按名字寻址会指错网关。
     * 有 id 时优先按 id 解析出 model/baseUrl/apiKey；id 失效（档案被删）再回退 [model] 名。
     */
    @SerialName("model_profile_id")
    val modelProfileId: String = "",
    @SerialName("max_input")
    val maxInput: Int = 0,
    @SerialName("context_window")
    val contextWindow: Int = 0,
    // 会话级预设 id（per-session agent 组合）。null 与 "full" 等价于全量模式。
    // 切换会话时由 Tabs.openWindow 同步到 PresetRuntime，保证极简/PTC 模式不跨会话泄漏。
    @SerialName("preset_id")
    val presetId: String? = null,
    /**
     * 窗口级「推理 / 深度思考」开关。
     *
     * 此前该开关只存在前端 DOM 的 class="on" 里和 ChatBridge 的运行时
     * SessionState.lastThinkingEnabled 中：切走窗口再回来、或页面重建后，按钮回到默认关，
     * 而后端仍可能沿用上一次的续聊值——表现为「我在 A 窗口开了推理，切到 B 再回来没了」。
     *
     * 落盘到 ChatSession 后，打开窗口时由 Tabs.openWindow 回填按钮状态，
     * 每个会话各自记住自己的开关，互不串味。旧会话缺字段时默认 false。
     */
    @SerialName("thinking_enabled")
        val thinkingEnabled: Boolean = false,
        /**
         * 窗口级「联网搜索」开关。
         *
         * 与 [thinkingEnabled] 成对：两个按钮都在窗口工具条上、都按会话各自记忆，
         * 但此前只有推理落盘 —— `setSessionOptions` 收了 search 却只 copy 了 thinkingEnabled，
         * 而 Tabs.openWindow 回填时把 search 硬编码成 false。表现是「开了搜索、切走再回来又关了」，
         * 而隔壁的推理开关还记得。旧会话缺字段时默认 false（与硬件默认一致）。
         */
        @SerialName("search_enabled")
        val searchEnabled: Boolean = false,
        /**
         * 当前选中的**分支叶子**（本地消息 id）。
         *
         * 重新生成 / 编辑重发都是「开新支」：旧分支留在磁盘上供用户切回，但喂给模型的上下文
         * 只能取一条链（否则同一提问的两条回答会同时进上下文）。取哪条就看它。
         *
         * 落盘的必要性：不存的话重启后只能退回「末尾那条所在的支」，用户上次特意切回的旧分支
         * 在重启后就丢了选择。空 = 从未选过（老会话），此时按末尾那条所在的支回退。
         */
        @SerialName("active_leaf_id")
        val activeLeafId: String? = null,
    /**
     * 排队消息：等**整轮结束**（不再调用工具、正文输出完）后，作为下一轮发出。
     *
     * 对齐 dsh `inbox.next-turn`：每条消息独占一轮。
     */
    @SerialName("inbox_next_turn")
    val inboxNextTurn: List<PendingMessage> = emptyList(),
    /**
     * 插话消息：在**工具执行完、工具结果回传模型之前**拼进同一批请求发出。
     *
     * 对齐 dsh `inbox.next-step`：不等整轮结束，模型立刻看到。
     * 与工具结果是**并列的独立消息**（assistant(tool_calls) → tool → user），不合并。
     */
    @SerialName("inbox_next_step")
    val inboxNextStep: List<PendingMessage> = emptyList(),
    /**
     * Web 自动化专用：本地会话与「网页站点会话」的稳定绑定键。
     *
     * 为什么需要：站点侧边栏按活跃度重排（当前会话上浮、新消息置顶），旧实现把网页列表**下标**
     * 直接当本地 id（web:0/1/2…），下标一漂移，消息就写进别的会话文件——历史错乱。
     * 现在本地 id 用稳定 UUID，绑定改靠此键：
     *  - 优先站点条目的稳定标识（data-id / href 里的 cid 等），见 WebBrowser 的 keyOf；
     *  - 取不到稳定 id 时回退用会话名（title）；
     *  - 新建会话站点还没命名 → 为空，首条消息后站点命名再回填。
     */
    @SerialName("site_key")
    val siteKey: String? = null,

    /**
     * 标题来源：区分「用户手动改过」与「AI/默认生成」。
     *
     * 自动重命名必须靠它判断该不该动手——只看 title 是否为空不够：
     * 用户手动改完标题后 title 非空，但下一次 AI 自动命名若没有这个标记，
     * 就无从知道「这是用户起的名字，不能覆盖」。
     *
     * 取值见 [TitleSource]；旧会话缺字段 → 默认 UNKNOWN（视为可能被用户改过，
     * 自动命名时不覆盖，宁可少改也不错改）。
     *
     * 刻意放在**参数列表末尾**：本类有大量位置参数调用（如
     * `ChatSession(id, "", false, 0.0, ...)`），插在中间会让后续位置参数全部错位。
     */
    @SerialName("title_source")
    val titleSource: TitleSource = TitleSource.UNKNOWN,

    /**
     * 归档标记：该会话是某条主线在压缩/轮换后「封存」下来的旧历史。
     *
     * 只影响**列表可见性**：归档会话默认不出现在会话列表与抽屉里，
     * 只能从「归档」入口进入；消息日志与续聊锚点一律原样保留，
     * 进去看就是完整的旧对话（不发、不改、不续）。
     *
     * 为什么用字段而不是挪目录：会话 id 是消息日志目录名，挪了就得迁移
     * 全部关联文件（消息 / 锚点 / 轮转 / workspace），一次失败就是历史丢失。
     */
    @SerialName("archived")
        val archived: Boolean = false,
    
        /**
         * 会话级「团队」开关：开 = 这一轮允许把活派给多个子 Agent。
         *
         * 为什么是**独立开关**而不是切到某个预设（照抄 harness 的 Agent Teams）：
         * 预设管的是「这个 Agent 怎么干活」（PTC 折叠 / 极简白名单 / 提示词），
         * 组队只是「这次的活要不要分出去」。绑到预设上，开一次团队就把用户的
         * PTC / 极简模式顶掉了，关掉还得回头猜原来是什么 —— 那不是开关该有的行为。
         *
         * 开启后的实际效果只有两件事：① 工具面补上派活/收消息那几个工具；
         * ② 系统提示词里多一段「你们共享同一个工作目录、怎么分工」的说明。
         */
        @SerialName("team_mode")
        val teamMode: Boolean = false,
    )
