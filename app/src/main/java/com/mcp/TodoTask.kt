package com.mcp

import java.util.UUID
import kotlinx.serialization.Serializable

// ─────────────────────────────────────────────────────────────
//  数据模型
// ─────────────────────────────────────────────────────────────

/** 待办来源：用户手动添加（待办页）。 */
const val TODO_SOURCE_USER = "user"

/** 待办来源：模型通过工具写入（todo_write / add_todo …）。 */
const val TODO_SOURCE_MODEL = "model"

@Serializable
data class TodoTask(
    val id: String = UUID.randomUUID().toString().take(8),
    val title: String = "",
    val status: TodoStatus = TodoStatus.PENDING,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val notes: String? = null,
    /**
     * 这条待办是谁写的。
     *
     * 现有存储是用户清单与模型计划共用一份，`todo_write` 的「整表替换」只能替换
     * 模型自己写的那部分——否则模型每规划一次就会把用户手写的待办全删掉。
     * 旧数据没有这个字段，默认按 user 处理：宁可让模型多看到几条，也不能让它在
     * 第一次整表替换时误删用户的东西。
     */
    val source: String = TODO_SOURCE_USER,
    
        /**
         * 这条待办是在**哪个会话**里产生的（主会话 id / 子代理 subSessionId）。
         *
         * 只做归属标记，**不参与寻址**：id 仍是全局唯一的 8 位随机串，
         * 更新/删除照旧按 id 或标题精确命中，不看会话。理由：待办页是全局视图，
         * 用户可能在一个会话里操作另一个会话创建的条目；会话一旦参与寻址，
         * 跨会话修改就会莫名「找不到任务」。
         *
         * null = 老数据或用户直接在待办页添加（没有会话上下文），显示为「本机」。
         */
        val sessionId: String? = null,
)

@Serializable
enum class TodoStatus(
    val label: String,
    /** Markdown 复选框语法 + UI 显示符号 */
    val mdBox: String,
    /**
     * 线上状态名，对齐 dsh `todo_write` 的三态 `pending | in_progress | completed`。
     *
     * failed / skipped 是本工程比 dsh 多的两态（用户手动标记失败或跳过），
     * 保持独立的线上值而不是折叠进 pending：折叠会让面板把「失败」显示成「待处理」，
     * 用户会以为还剩一件没做完的事，实际那件事已经放弃了。
     */
    val wire: String,
) {
    PENDING    ("待办",   "[ ]", "pending"),
    IN_PROGRESS("进行中", "[~]", "in_progress"),
    DONE       ("已完成", "[x]", "completed"),
    FAILED     ("失败",   "[!]", "failed"),
    SKIPPED    ("跳过",   "[-]", "skipped");

    /** 下一个可切换状态（UI 点击循环） */
    fun next(): TodoStatus = when (this) {
        PENDING     -> IN_PROGRESS
        IN_PROGRESS -> DONE
        DONE        -> SKIPPED
        FAILED      -> PENDING
        SKIPPED     -> PENDING
    }

    companion object {
        fun fromString(s: String): TodoStatus = when (s.trim().lowercase()) {
            "done", "completed", "finish", "已完成", "完成", "x" -> DONE
            "in_progress", "inprogress", "doing", "进行中", "~", "/" -> IN_PROGRESS
            "failed", "fail", "失败", "!" -> FAILED
            "skipped", "skip", "跳过", "-" -> SKIPPED
            else -> PENDING
        }
    }
}
