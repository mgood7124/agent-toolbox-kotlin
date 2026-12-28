package com.mcp.data.subagent

import com.mcp.core.session.SESSION_HEADER_VERSION
import com.mcp.core.session.SessionEvent
import com.mcp.core.session.SessionHeader
import com.mcp.core.session.SessionObservation
import com.mcp.core.session.SessionPersistencePort
import com.mcp.core.session.SessionProjectionTable
import com.mcp.core.session.SessionQueryPort
import com.mcp.core.session.readColdSessionLog
import com.mcp.core.subagent.SubagentError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * 子 Agent 会话日志的落盘与查询（照抄 deepseek-harness 的
 * `session-persistence-jsonl` + `session-query`）。
 *
 * 每个子 Agent 一个 append-only 文件：`<filesDir>/subagent/<childId>.jsonl`，
 * 首行 header、其后每行一条事件。**seq 就是行下标**，前缀切片因此天然可接管。
 *
 * 三条从主会话那边继承来的纪律：
 * - **torn tail 自愈**：末尾没有换行且解不出来的半行忽略并截断，不丢弃已提交前缀；
 * - **原子覆写**：临时文件 + 同目录 rename；
 * - **原子物化**：header 与首条事件一起落盘，避免出现「有事件没 header」的日志。
 */
class SubagentSessionStore(
    private val root: File,
    /** 目录里最多保留多少个子会话；超出按最后修改时间淘汰最老的。 */
    private val maxSessions: Int = 200,
    private val projections: SessionProjectionTable = SessionProjectionTable(
        emptyList(),
    ),
    /** 活会话优先：有活的就读活的（由 :app 注入，见 AGENTS.md §1.3）。 */
    private val liveProvider: (String) -> SessionObservation? = { null },
    private val onWarn: (String) -> Unit = {},
) : SessionPersistencePort, SessionQueryPort {

    private val lock = Any()

    private fun file(childId: String): File = File(root, safeName(childId) + ".jsonl")

    /**
     * 会话 id 到文件名的映射：只留字母数字与 -_ .。
     *
     * 为什么要转义：子会话 id 会出现在磁盘路径上，
     * 一个 `../` 就足以让日志写到目录之外去。
     */
    private fun safeName(childId: String): String {
        val sb = StringBuilder(childId.length)
        for (ch in childId) {
            // 点也转义掉：文件名里出现完整的 ".." 段就等于把路径交出去了，
            // 而「路径上不可信」这件事不该靠调用方自觉。
            if (ch.isLetterOrDigit() || ch == '-' || ch == '_') sb.append(ch)
            else sb.append('~').append(ch.code.toString(16))
        }
        return sb.toString()
    }

    // ── 持久化端口 ──────────────────────────────────────────────────────────

    override fun readRaw(sessionId: String): String? {
        val f = file(sessionId)
        if (!f.exists()) return null
        return runCatching { f.readText() }.getOrNull()
    }
    /** 流式读取（供列表摘要等只需要少量行的调用方，避免把整份子会话日志读进内存）。 */
    fun openReader(sessionId: String): java.io.BufferedReader? {
        val f = file(sessionId)
        if (!f.exists()) return null
        return runCatching { f.bufferedReader(Charsets.UTF_8) }.getOrNull()
    }


    override fun write(sessionId: String, text: String) {
        val f = file(sessionId)
        runCatching { f.parentFile?.mkdirs() }
        val tmp = File(f.parentFile, f.name + "." + System.nanoTime() + ".tmp")
        runCatching {
            tmp.writeText(text)
            if (!tmp.renameTo(f)) f.writeText(text)
        }.onFailure { onWarn("子 Agent 会话 " + sessionId + " 写入失败: " + it.message) }
        if (tmp.exists()) runCatching { tmp.delete() }
    }

    override fun appendLine(sessionId: String, line: String) {
        synchronized(lock) {
            runCatching {
                val f = file(sessionId)
                f.parentFile?.mkdirs()
                f.appendText(line + "\n")
            }.onFailure { onWarn("子 Agent 会话 " + sessionId + " 追加失败: " + it.message) }
        }
    }

    override fun delete(sessionId: String) {
        deleteSession(sessionId)
    }

    /**
     * 删掉一个子会话的整份日志。
     *
     * 返回是否真的删掉了：调用方（删除子 Agent 的入口）要拿它决定成没成功——
     * 一个被 runCatching 吞掉的失败会变成「界面说删了、文件还在」。
     * 端口签名是 Unit，故另开一个带返回值的入口，两边共用同一份实现。
     */
    fun deleteSession(sessionId: String): Boolean {
        val f = file(sessionId)
        // 没有这个文件 = 已经不在了：对删除而言这算成功（幂等），不是失败。
        if (!f.exists()) return true
        return runCatching { f.delete() }.getOrDefault(false)
    }

    override fun lastModified(sessionId: String): Double {
        val f = file(sessionId)
        return if (f.exists()) f.lastModified() / 1000.0 else 0.0
    }

    override fun length(sessionId: String): Long {
        val f = file(sessionId)
        return if (f.exists()) f.length() else 0L
    }

    /** 原子物化：header 与首批事件一次落盘。 */
    fun materialize(childId: String, header: SessionHeader, events: List<SessionEvent>) {
        val text = buildString {
            append(HEADER_JSON.encodeToString(SessionHeader.serializer(), header)).append('\n')
            for (e in events) append(SubagentEventCodec.encodeLine(e)).append('\n')
        }
        write(childId, text)
    }

    // ── 查询端口 ────────────────────────────────────────────────────────────

    /** 冷读：读一个子会话并**配平**（崩溃留下的半截 turn 会被合成闭合事件补齐）。 */
    fun coldRead(childId: String): SessionObservation? {
        val raw = readRaw(childId) ?: return null
        val lines = raw.lines()
        if (lines.isEmpty()) return null
        val header = runCatching {
            HEADER_JSON.decodeFromString(SessionHeader.serializer(), lines[0])
        }.getOrElse {
            throw SubagentError(
                "子 Agent 会话 " + childId + " 的 header 不可解析，拒���解释这篇日志",
                SubagentError.PERSISTENCE_UNAVAILABLE,
            )
        }
        if (header.version != SESSION_HEADER_VERSION) {
            throw SubagentError(
                "子 Agent 会话 " + childId + " 的格式版本是 " + header.version +
                    "，本运行时只认 " + SESSION_HEADER_VERSION + "，拒绝按新语义硬解",
                SubagentError.PERSISTENCE_UNAVAILABLE,
            )
        }
        val endsWithNewline = raw.endsWith("\n")
        val events = ArrayList<SessionEvent>()
        var torn = false
        for (i in 1 until lines.size) {
            if (i == lines.size - 1 && lines[i].isEmpty()) break
            val ev = SubagentEventCodec.decodeLine(lines[i])
            if (ev == null) {
                // 最后一行且无换行结尾 → 崩溃半行，忽略并标记；下次追加时截断自愈。
                if (i == lines.lastIndex && !endsWithNewline) torn = true
                break
            }
            events.add(ev.copy(seq = events.size.toLong()))
        }
        if (torn) heal(childId, header, events)
        SubagentEventCodec.verifyVocabulary(events)?.let {
            throw SubagentError(
                "子 Agent 会话 " + childId + " 的日志不可解释：" + it,
                SubagentError.PERSISTENCE_UNAVAILABLE,
            )
        }
        val cold = readColdSessionLog(header, events)
        return SessionObservation(
            source = SessionObservation.Source.PREPARED,
            header = cold.header,
            inheritedEventCount = cold.inheritedEventCount,
            events = cold.events,
            projections = projections.fold(cold.header, cold.events),
            revision = length(childId),
        )
    }

    /** 读一个子会话：活会话优先，其次冷读。 */
    override fun observeSession(sessionId: String): SessionObservation? =
        liveProvider(sessionId) ?: coldRead(sessionId)

    override fun listSessionIds(): List<String> {
        val files = runCatching { root.listFiles()?.toList() ?: emptyList() }.getOrDefault(emptyList())
        val ids = files.filter { it.isFile && it.name.endsWith(".jsonl") }
            .sortedBy { it.lastModified() }
            .map { it.name.removeSuffix(".jsonl") }
        return if (ids.size <= maxSessions) {
            ids
        } else {
            // 目录是给人看的历史，不是台账：超出上限就淘汰最老的。
            ids.takeLast(maxSessions)
        }
    }

    /** 该子会话当前是否活着（活会话优先）。 */
    fun isLive(childId: String): Boolean = liveProvider(childId) != null

    /** 截断崩溃半行，回写已提交前缀。 */
    private fun heal(childId: String, header: SessionHeader, events: List<SessionEvent>) {
        onWarn("子 Agent 会话 " + childId + " 尾部有崩溃半行，已截断自愈")
        materialize(childId, header, events)
    }

    companion object {
        private val HEADER_JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}
