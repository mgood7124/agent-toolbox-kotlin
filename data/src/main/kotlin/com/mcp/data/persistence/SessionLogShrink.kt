package com.mcp.data.persistence

import java.security.MessageDigest

/**
 * 落盘层的「大字段外置」。
 *
 * 起因（线上 OOM 事故，2026-11-16 15:02:59，dropbox `data_app_crash@1794812579213`）：
 * 某个会话的 `oa_msg_*.json` 长到 123 MB —— 其中 `ptc/result` 91.8 MB（615 条，平均 156 KB）、
 * `ptc/call` 26.2 MB（615 条，几乎全是 58 次 `write_file` 的整篇 HTML 入参）。原因是改前端时
 * 「read_file 整篇回读 → write_file 整篇写回」被原样沉淀进历史。打开该会话时
 * [PersistenceCoordinator] 走 `readRaw`（整文件 `readText`，UTF-16 化后约 250 MB）→
 * [SessionEventLog.scan] 的 `split("\n")` 再复制一份 → 全量解码成对象再一份，
 * 叠加后越过 512 MB 堆上限，主线程在 `Choreographer.doFrame` 里 `OutOfMemoryError`。
 *
 * 策略：**写入磁盘前**把超长字段换成「引用串 + 预览」，原文按内容指纹外置成独立小文件。
 * - 只碰工具通道（ptc 事件、`toolCall`、`ptcCalls`）；用户/助手的正文（`message.content`）不动，
 *   避免改变模型上下文的语义。
 * - 引用串仍是普通 JSON 字符串：旧版本/未知读取方只会把它当文本，向后兼容、可回滚。
 * - 读取路径**不还原**（还原就等于把 96 MB 再拉回内存），需要全文时用 [resolve] 按引用取。
 * - 内容寻址（长度 + 头尾指纹）：同一份 HTML 被反复写入只落一份，天然去重。
 *
 * 实测收益：把上面那份 123 MB 日志的单条上限压到 4 KB 后是 4.4 MB（−96.4%），8 KB 时 6.6 MB。
 */
object SessionLogShrink {

    /** 单字段允许内联的最大字符数；超过则外置。8 KB ≈ 一次正常工具输出的量级。 */
    const val MAX_INLINE_CHARS = 8 * 1024

    /** 外置后仍留在日志里的预览长度：至少让人和模型看到开头，不至于变成一个黑洞字段。 */
    const val PREVIEW_CHARS = 1200

    /** 引用串前缀。刻意选非常用字符，避免与真实内容混淆。 */
    const val MARK = "«spill:"

    /**
     * 外置根目录名（相对 `filesDir`），单一事实来源：后端写入路径与清理路径都从这里取。
     *
     * 不复用 `spill` —— 那是上下文层 ToolResultSpill 的命名空间（`spill/<sessionId>/`，
     * 自带配额淘汰与孤儿回收）。两套目录混用会被对方的 GC 误删。
     */
    const val SPILL_ROOT_DIR = "log-shrink"

    private const val MARK_END = '»'

    private val HEX = "0123456789abcdef".toCharArray()

    private class Ctx(val sid: String, val tag: String, val backend: PersistenceBackend)

    /**
     * 对一个事件做写盘前的外置。只在工具通道上动手：
     * - `ptc/call` / `ptc/result` 事件的 [SessionLogEvent.content]；
     * - 任意事件的 `toolCall.arguments` / `toolCall.result`；
     * - 任意事件的 `ptcCalls[*].arguments` / `ptcCalls[*].result`。
     *
     * 后端不提供 spill 能力（内存/测试后端）时原样返回，行为与改动前完全一致。
     */
    fun shrink(ev: SessionLogEvent, sid: String, tag: String, backend: PersistenceBackend): SessionLogEvent {
        if (backend.spillRoot == null) return ev
        val ctx = Ctx(sid, tag, backend)

        val content =
            if (SessionEventLog.isPtcType(ev.type)) spill(ev.content, ctx) else ev.content
        val toolCall = ev.toolCall?.let { tc ->
            val a = spill(tc.arguments, ctx)
            val r = spill(tc.result, ctx)
            if (a === tc.arguments && r === tc.result) tc else tc.copy(arguments = a, result = r)
        }
        val ptcCalls = if (ev.ptcCalls.isEmpty()) ev.ptcCalls else ev.ptcCalls.map { call ->
            val a = spill(call.arguments, ctx)
            val r = spill(call.result, ctx)
            if (a === call.arguments && r === call.result) call else call.copy(arguments = a, result = r)
        }

        if (content === ev.content && toolCall === ev.toolCall && ptcCalls === ev.ptcCalls) return ev
        return ev.copy(content = content, toolCall = toolCall, ptcCalls = ptcCalls)
    }

    /** 该文本是否已经是外置引用串。 */
    fun isReference(text: String): Boolean =
        text.length > MARK.length + 2 && text.startsWith(MARK) && text.indexOf(MARK_END) > MARK.length

    /**
     * 二进制内容的引用前缀（图片等）。与文本外置共用 `log-shrink/<tag>/<sid>/` 目录与内容寻址，
     * 只是前缀不同：读取方据此决定要不要还原成 data URL。
     */
    const val BINARY_MARK = "«blob:"

    /**
     * 把一段 base64 二进制（图片）写进外置区，返回可直接写进历史正文的引用串。
     *
     * 为什么走文件：base64 内联进会话日志是灾难 —— 一张 6.9 MB 的 jpg ≈ 9 MB 文本，
     * 而日志每次 rebuild / 压缩都会整份重写，几轮就上百 MB（历史事故：123 MB 日志打爆堆）。
     * 内容寻址保证同一张图反复发送只落一份；引用串本身只有几十字节。
     *
     * 落盘失败返回空串：调用方据此决定「这张图没法持久化」，而不是写一条指向空气的引用。
     */
    fun spillBinary(filesDir: java.io.File, tag: String, sid: String, mime: String, base64: String): String {
        if (base64.isEmpty()) return ""
        val md = MessageDigest.getInstance("SHA-256")
        md.update(base64.toByteArray(Charsets.UTF_8))
        val bytes = md.digest()
        val sb = StringBuilder(48)
        for (i in 0 until 12) {
            val v = bytes[i].toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        val rel = spillRelDir(tag, sid) + "/" + sb.toString() + ".b64"
        val out = java.io.File(java.io.File(filesDir, SPILL_ROOT_DIR), rel)
        out.parentFile?.mkdirs()
        val tmp = java.io.File(out.parentFile, out.name + ".tmp")
        tmp.writeText(base64)
        if (!tmp.renameTo(out) && !out.exists()) return ""
        return BINARY_MARK + rel + "#" + mime + "#" + base64.length + MARK_END
    }

    /**
     * 从历史正文里取出所有二进制引用（图片）。
     *
     * 历史是模型上下文的唯一来源（seedOpenAIMessages 只从 history 派生缓冲），所以图片必须
     * 在**正文**里留下可还原的痕迹：`«blob:<rel>#<mime>#<len>»`。解析失败的行直接跳过——
     * 那是别的内容，不是图片引用。
     */
    fun binaryRefs(text: String): List<BinaryRef> {
        if (!text.contains(BINARY_MARK)) return emptyList()
        val out = ArrayList<BinaryRef>()
        var from = 0
        while (true) {
            val start = text.indexOf(BINARY_MARK, from)
            if (start < 0) break
            val end = text.indexOf(MARK_END, start)
            if (end < 0) break
            val body = text.substring(start + BINARY_MARK.length, end)
            val parts = body.split('#')
            if (parts.size >= 3) {
                out.add(BinaryRef(rel = parts[0], mime = parts[1], chars = parts[2].toIntOrNull() ?: 0))
            }
            from = end + 1
        }
        return out
    }

    /** 一条二进制引用的元数据。 */
    data class BinaryRef(val rel: String, val mime: String, val chars: Int)

    /**
     * 引用串 → 外置文件相对路径；不是引用串返回 null。
     * 引用串形态：`«spill:<tag>/<sid>/<fingerprint>.txt#<原字符数>»` + 预览正文。
     */
    fun referencePath(text: String): String? {
        if (!isReference(text)) return null
        val body = text.substring(MARK.length, text.indexOf(MARK_END))
        val hashAt = body.lastIndexOf('#')
        if (hashAt <= 0) return null
        return body.substring(0, hashAt)
    }

    /**
     * 按引用取回原文；取不到（后端不支持 / 文件被清理）返回 null。
     *
     * [maxChars] 用于 UI「展开全文」这类场景：原文可能有几十 MB，全读回来就又把内存问题带回来了。
     * 传了上限时走 [PersistenceBackend.readSpillHead] 做限长读取（文件后端是流式读，不会整份进内存）。
     */
    fun resolve(text: String, backend: PersistenceBackend, maxChars: Int = Int.MAX_VALUE): String? {
        val rel = referencePath(text) ?: return null
        return if (maxChars == Int.MAX_VALUE) backend.readSpill(rel) else backend.readSpillHead(rel, maxChars)
    }

    private fun spill(text: String, ctx: Ctx): String {
        if (text.length <= MAX_INLINE_CHARS) return text
        // 幂等：已是引用串就不再外置（overlayPtcCalls / rebuild 会把读出来的引用串原样写回）
        if (isReference(text)) return text
        val rel = relativePath(ctx.tag, ctx.sid, text)
        // 落盘失败就保留原文：宁可这条日志大一点，也绝不丢数据
        if (!ctx.backend.writeSpill(rel, text)) return text
        return buildString(PREVIEW_CHARS + 256) {
            append(MARK).append(rel).append('#').append(text.length).append(MARK_END)
            append('\n')
            append(text, 0, PREVIEW_CHARS)
            append("\n…（原 ").append(text.length).append(" 字符已外置到 log-shrink/").append(rel).append("，按需取回）")
        }
    }

    /**
     * 某会话的外置目录（相对 `<filesDir>/spill`，例如 `oa/8cc07f5e-…`）。
     *
     * 单独暴露的原因：删除会话 / 清空后端时，清理方必须按**同一套规则**定位目录，
     * 否则外置文件就成了只增不减的垃圾。
     */
    fun spillRelDir(tag: String, sid: String): String {
        val dirTag = sanitize(tag)
        val dirSid = sanitize(sid.removePrefix("$tag-"))
        return if (dirTag.isEmpty()) dirSid else "$dirTag/$dirSid"
    }

    private fun relativePath(tag: String, sid: String, text: String): String =
        spillRelDir(tag, sid) + "/" + fingerprint(text) + ".txt"

    /**
     * 内容指纹：长度 + 头 4 KB + 尾 4 KB 的 SHA-256 前 24 位。
     *
     * 为什么不对全文求哈希：待外置的文本可能接近 100 MB，`toByteArray()` 会再分配一份等长字节数组，
     * 那正是我们要避免的事。头尾采样对本场景（整篇 HTML/日志的小幅改版）已经足够区分。
     */
    private fun fingerprint(text: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val edge = minOf(text.length, 4096)
        md.update(text.length.toString().toByteArray(Charsets.UTF_8))
        md.update(text.substring(0, edge).toByteArray(Charsets.UTF_8))
        md.update(text.substring(text.length - edge).toByteArray(Charsets.UTF_8))
        val bytes = md.digest()
        val sb = StringBuilder(48)
        for (i in 0 until 12) {
            val v = bytes[i].toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return sb.toString()
    }

    private fun sanitize(raw: String): String {
        val sb = StringBuilder(minOf(raw.length, 64))
        for (ch in raw) {
            if (sb.length >= 64) break
            sb.append(if ((ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '.' || ch == '_' || ch == '-') ch else '_')
        }
        return sb.toString()
    }
}
