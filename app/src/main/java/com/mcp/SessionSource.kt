package com.mcp

import com.mcp.core.chat.ChatMessage

/**
 * 一个「消息存放在别处」的会话的读写口（子 Agent 会话接进主链路用的唯一接缝）。
 *
 * 为什么需要它：子 Agent 的转录在 @BT@files/subagent/<id>.jsonl@BT@ 的事件流里，
 * 不是主会话那张消息表。此前为它另做了一套页面 + 一整套桥桩方法，
 * 结果是同一个东西两套实现——字段名对不上就弹「尚未登录」，删条记录还得重写一遍删除流程。
 *
 * 有了它，子 Agent 会话就是**普通会话**：同一个 chat.html、同一座 ChatBridge、
 * 同一套历史加载与事件推送，差别只剩「消息从哪来回」。
 */
interface SessionSource {
    /** 它挂在哪个父会话下面（投递与授权都要用它）。 */
    val parentSessionId: String

    /** 按时间顺序的完整转录。 */
    fun history(): List<ChatMessage>

    /** 追加一条用户消息（对子 Agent 就是 send_message：给它加一轮任务）。 */
    suspend fun send(text: String)

    /** 删掉这份会话（连同它的存储）。 */
    suspend fun delete(): Boolean

    /**
     * 它此刻是否还有后台工作在跑。
     *
     * 给「派发后收尾判定」用：子 Agent 冷启动时会有一段完全静默的时期（
     * 模型首 token 之前不落任何盘），此时不能仅凭「没新内容」就判定它结束了——
     * 那会让输入框提前解锁、后续产出全部丢失。
     *
     * 默认 false：多数来源（同步可判的实现）不需要这个信号。
     */
    fun isActive(): Boolean = false

    /**
     * 订阅「有新产出」的通知（对齐主 Agent 的推送：事件一到就上屏，不轮询）。
     *
     * 与 [isActive] 配对使用：回调负责推内容，[isActive] 负责判断什么时候算收完。
     *
     * @return 取消订阅的函数；**调用方必须持有并调用它** —— 漏了就是泄漏：
     *   子 Agent 会一直往一个已经没人看的页面推事件。默认 null = 不支持订阅。
     */
    fun onAppend(cb: () -> Unit): (() -> Unit)? = null
}
/**
 * 归档会话的只读来源：把一段**已经封存**的历史接进主聊天链路展示。
 *
 * 为什么用 [SessionSource] 而不是另做只读页面：主链路已经有一整套
 * 「历史加载 → 分页 → 渲染 → 只读判定」的实现（`isCurrentSessionReadOnly()` 认的就是
 * 「该会话挂着外部来源」）。挂上它，归档会话天然获得：
 *  - 输入框被页面的只读态封掉（发不出去，不会往封存的历史里追加消息）；
 *  - 渲染、分页、工具卡片全部与普通会话同款；
 *  - 删除 / 重命名等管理动作复用既有链路。
 *
 * [send] 恒为 no-op 并记录一条告警：真走到这里说明上游的只读判定失效了，
 * 与其静默改写历史，不如让它明确失败。
 */
class ArchivedSessionSource(
    private val archiveId: String,
    private val archiveTitle: String,
    private val messages: List<ChatMessage>,
) : SessionSource {

    // 归档没有活的父会话：它不参与任何投递 / 授权，空串即可（不会被用到）。
    override val parentSessionId: String = ""

    override fun history(): List<ChatMessage> = messages

    override suspend fun send(text: String) {
        com.mcp.LogStore.w("SESS", "归档会话不可发送（只读） session=$archiveId title=$archiveTitle")
    }

    // 归档的删除应当走「从归档列表里移除」而不是删消息文件（那是唯一的历史副本），
    // 所以这里返回 false：让上层的删除流程如实报告「这条不能这样删」。
    override suspend fun delete(): Boolean = false

    override fun isActive(): Boolean = false
}
