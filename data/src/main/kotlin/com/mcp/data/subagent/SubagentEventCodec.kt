package com.mcp.data.subagent

import com.mcp.core.session.SessionEvent
import com.mcp.core.session.SessionEventTypes
import com.mcp.core.session.unknownEventReason
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * 子 Agent 会话日志的事件编解码（照抄 deepseek-harness 的落盘侧）。
 *
 * **与主会话日志是两套格式**，这是刻意的：
 * 主会话事件是「消息形状」（[com.mcp.data.persistence.SessionLogEvent]），
 * 子 Agent 日志走 deepseek-harness 的事件信封（type/seq/time/data/ignorable），
 * 因为子 Agent 会话除了对话还要落 descriptor、catalog、inbox 这些**结构化事实**。
 *
 * 两套并存的好处：主会话格式一个字没动，存量会话零回归风险；
 * 坏处是子 Agent 会话不能被主会话的扫描器读——但它本来也不该被主会话读。
 */
object SubagentEventCodec {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    /** 序列化成一行（不含换行）。 */
    fun encodeLine(event: SessionEvent): String {
        val obj = buildJsonObject {
            put("type", event.type)
            put("seq", event.seq)
            put("time", event.time)
            put("data", event.data)
            put("ignorable", event.ignorable)
            event.surfaceOp?.let { put("surfaceOp", it) }
        }
        return obj.toString()
    }

    /** 解一行。解不出来返回 null（torn tail 由调用方处理）。 */
    fun decodeLine(line: String): SessionEvent? = runCatching {
        val o = json.parseToJsonElement(line).jsonObject
        SessionEvent(
            type = (o["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return null,
            seq = (o["seq"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() ?: return null,
            time = (o["time"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() ?: 0L,
            data = o["data"] as? JsonObject ?: JsonObject(emptyMap()),
            ignorable = (o["ignorable"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true",
            surfaceOp = (o["surfaceOp"] as? kotlinx.serialization.json.JsonPrimitive)?.content,
        )
    }.getOrNull()

    /**
     * 校验整篇日志的事件类型都在封闭表内。
     *
     * @return null 表示可解释；否则是一条面向人的可读原因。
     */
    fun verifyVocabulary(events: List<SessionEvent>): String? {
        for (e in events) {
            unknownEventReason(e)?.let { return it }
        }
        return null
    }
}
