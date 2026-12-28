package com.mcp.core.chat

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

/**
 * 待发消息的来源。对齐 deepseek-harness 的 source.kind：
 * 模型侧所有注入内容都是 user message，差异只在持久 source/meta。
 * 旧数据缺字段时默认 USER，保证老队列 JSON 可反序列化。
 */
@Serializable
enum class PendingMessageSource {
    USER,
    QUEUE,
    STEER,
    TASK_NOTICE,
    AGENT_NOTICE,
    RUNTIME_CONTEXT,
}

/**
 * 一条待发消息（排队 / 插话 / 后台通知）。
 *
 * 为什么单独建模而不是复用 ChatMessage：待发消息还没有 id / parentId，
 * 也还没进历史；它只是「已经写下、但还没发给模型」的意图。
 * 后台通知也复用本模型：模型侧是普通 user message，source 只留在持久队列/历史元数据里。
 * 落盘到 [ChatSession] 后进程重启仍在（对齐 dsh 的 durable inbox）。
 */
@Serializable
data class PendingMessage(
    /** 稳定 id：用于前端删除单条、去重。 */
    val id: String,
    val text: String,
    @SerialName("image_urls")
    val imageUrls: List<String> = emptyList(),
    @SerialName("ref_file_ids")
    val refFileIds: List<String> = emptyList(),
    /** 入队时刻（毫秒），前端排序与「等了多久」提示用。 */
    @SerialName("created_at")
    val createdAt: Long = 0L,
    /**
     * 送达时写进会话记录的那条历史消息 id（本地 id）；null = 还没送达 / 还没落盘。
     *
     * 为什么需要：插话离开队列后要「先落历史、再进请求」，而这条消息此后仍可能被收尾路径
     * 再处理一次（停止 / 发送失败）。没有它就只能靠正文是否相同来判断「是不是已经写过」，
     * 用户同一句话说两遍时立刻分不清，结果是重复落盘或漏落盘。
     */
    @SerialName("stored_message_id")
    val storedMessageId: String? = null,
    /** 来源（对齐 harness source.kind）。旧队列缺省为 USER。 */
    @SerialName("source")
    val source: PendingMessageSource = PendingMessageSource.USER,
    /** 来源摘要（任务 label / agent 名）。 */
    @SerialName("source_summary")
    val sourceSummary: String = "",
    /** 来源 id（任务 id / agent originId）。 */
    @SerialName("source_origin_id")
    val sourceOriginId: String = "",
    /**
     * 目标轮的预留凭据（对齐 dsh 的 reserve → admit）：目标 id / revision / 轮次。
     *
     * 为什么必须随消息一起留在队列里：排队 ≠ 已经跑过。轮次预算只能在消息**真正进请求**
     * 的那一刻记账（见 GoalDriver.admitRound），否则中途 edit / pause / clear 之后这条
     * 过期提示仍会吃掉一轮预算。非目标轮三者都是空/0。
     */
    @SerialName("goal_id")
    val goalId: String = "",
    @SerialName("goal_revision")
    val goalRevision: Int = 0,
    @SerialName("goal_round")
    val goalRound: Int = 0,
)
