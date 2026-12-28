package com.mcp.composition.plugin

import android.content.Context
import com.mcp.LogStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * dsh 插件向宿主**反向请求服务**的实现。
 *
 * ## 为什么需要这一层
 *
 * 垫片里 ctx.terminals / ctx.fs / ctx.subagents 以前是万能桩：插件调用不报错、
 * 拿到 undefined、然后在下游某处炸开（「Cannot read properties of undefined」）。
 * 那是本次排查里最耗时的一类故障 —— 它把「服务没接」伪装成「插件有 bug」。
 *
 * 现在这些调用转成 NDJSON 反向请求打回宿主，由本对象执行（真起进程、真读文件、
 * 真读注册表）。出错一律抛，由 DshPluginBridge.serveHostCall 包成 ok=false 回给垫片；
 * **绝不返回空值假装成功**。
 */
object DshHostServices {

    private const val TAG = "DSH"

    /** 终端会话：一个插件的终端 = 一个 PRoot 交互进程。 */
    private class TermSession(
        val id: String,
        val owner: String,
        val process: Process,
        val buffer: StringBuilder,
        @Volatile var closed: Boolean = false,
        @Volatile var closedAt: Long = 0L,
    )

    private val terminals = ConcurrentHashMap<String, TermSession>()
    private var nextTerm = 0

    /** 每次加载新建一个 handler，绑定到具体插件（终端按插件隔离）。 */
    fun handlerFor(context: Context, pluginId: String): (String, JsonObject) -> JsonElement? =
        { method, args ->
            when (method) {
                "terminals.spawn" -> {
                    val owner = args["owner"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val req = args["request"]?.let { runCatching { it.jsonObject }.getOrNull() }
                    val cwd = req?.get("cwd")?.jsonPrimitive?.contentOrNull.orEmpty()
                    spawnTerminal(context, pluginId, owner, cwd)
                }
                "terminals.send" -> {
                    val id = args["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val text = args["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val submit = args["submit"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
                    sendTerminal(pluginId, id, text, submit)
                }
                "terminals.read" -> {
                    val id = args["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val req = args["request"]?.let { runCatching { it.jsonObject }.getOrNull() }
                    val offset = req?.get("offset")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                    val count = req?.get("count")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 200
                    readTerminal(pluginId, id, offset, count)
                }
                "terminals.list" -> buildJsonObject {
                    put(
                        "sessions",
                        JsonArray(
                            terminals.values.filter { it.owner.startsWith(pluginId) && !it.closed }.map { s ->
                                buildJsonObject {
                                    put("id", s.id)
                                    put("name", s.id)
                                    put("status", if (s.closed) "closed" else "running")
                                }
                            },
                        ),
                    )
                }
                "terminals.kill" -> killTerminal(pluginId, args["id"]?.jsonPrimitive?.contentOrNull.orEmpty())
                "terminals.signal" -> signalTerminal(
                    pluginId,
                    args["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    args["signal"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )

                "fs.read" -> {
                    val f = safeFile(context, args["path"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    buildJsonObject { put("text", f.readText()) }
                }
                "fs.write" -> {
                    val f = safeFile(context, args["path"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    f.parentFile?.mkdirs()
                    f.writeText(args["data"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    buildJsonObject { put("bytes", f.length()) }
                }
                "fs.list" -> {
                    val f = safeFile(context, args["path"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "." })
                    val base = if (f.isDirectory) f else (f.parentFile ?: f)
                    val kids = base.listFiles()?.sortedBy { it.name }.orEmpty()
                    buildJsonObject {
                        put(
                            "entries",
                            JsonArray(
                                kids.map { k ->
                                    buildJsonObject {
                                        put("name", k.name)
                                        put("path", k.absolutePath)
                                        put("dir", k.isDirectory)
                                        put("size", k.length())
                                    }
                                },
                            ),
                        )
                    }
                }
                "fs.exists" -> {
                    val f = safeFile(context, args["path"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    buildJsonObject { put("exists", f.exists()) }
                }
                "fs.stat" -> {
                    val f = safeFile(context, args["path"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    if (!f.exists()) throw IllegalStateException("路径不存在: " + f.absolutePath)
                    buildJsonObject {
                        put("path", f.absolutePath)
                        put("dir", f.isDirectory)
                        put("size", f.length())
                        put("modified", f.lastModified())
                    }
                }

                "subagents.listChildren" -> listChildren(
                    context,
                    args["parent"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )

                // 没实现的方法**明确报错**。给桩会让插件以为成功，然后拿 undefined 往下走。
                else -> throw IllegalStateException("宿主未实现服务方法: " + method)
            }
        }

    // ───────────────────────── 终端 ─────────────────────────

    private fun spawnTerminal(context: Context, pluginId: String, owner: String, cwd: String): JsonElement {
        // 自然退出的终端只会被标记 closed、不会从 map 摘除（旧行为保留了「已关闭」错误语义），
        // 但每个 TermSession 还带着最多 400k 字符的输出缓冲。下次开终端前把过量的已关闭会话
        // 淘汰掉，最多保留最近 [MAX_CLOSED_TERMINALS] 个（活跃终端不受影响）。
        pruneClosedTerminals()
        val id = "t" + (++nextTerm)
        val cd = if (cwd.isNotBlank() && File(cwd).isDirectory) "cd " + shellQuote(cwd) + " && " else ""
        val proc = com.mcp.ProotEnvironment.startInteractive(context, cd + "exec bash --noprofile --norc -i")
        val buffer = StringBuilder()
        val session = TermSession(id, pluginId + "#" + owner, proc, buffer)
        terminals[id] = session
        // 后台抽干 stdout：不读会把它阻塞在写满的管道上，表现为「终端卡住不动」。
        Thread({
            runCatching {
                val reader = proc.inputStream.bufferedReader()
                val buf = CharArray(4096)
                while (true) {
                    val n = reader.read(buf)
                    if (n <= 0) break
                    synchronized(buffer) {
                        buffer.append(buf, 0, n)
                        // 终端是长活的，不裁剪会一路涨到 OOM。
                        if (buffer.length > 400_000) buffer.delete(0, buffer.length - 300_000)
                    }
                }
            }
            session.closed = true
            session.closedAt = System.currentTimeMillis()
        }, "dsh-term-" + id).apply { isDaemon = true }.start()
        LogStore.i(TAG, "插件 " + pluginId + " 开了终端 " + id)
        return buildJsonObject {
            put("sessionId", id)
            put("id", id)
            put("status", "running")
        }
    }

    private fun pruneClosedTerminals(maxClosed: Int = MAX_CLOSED_TERMINALS) {
        val closed = terminals.values.filter { it.closed }
        if (closed.size <= maxClosed) return
        closed.sortedBy { it.closedAt }
            .dropLast(maxClosed)
            .forEach { terminals.remove(it.id, it) }
    }

    /** 自然退出的终端保留最近多少个（再多在下次 spawn 时淘汰，释放其输出缓冲）。 */
    private const val MAX_CLOSED_TERMINALS = 16

    private fun findTerm(pluginId: String, id: String): TermSession {
        val s = terminals[id] ?: throw IllegalStateException("终端不存在: " + id)
        if (!s.owner.startsWith(pluginId)) throw IllegalStateException("终端不属于本插件: " + id)
        return s
    }

    private fun sendTerminal(pluginId: String, id: String, text: String, submit: Boolean): JsonElement {
        val s = findTerm(pluginId, id)
        if (s.closed) throw IllegalStateException("终端已关闭: " + id)
        // 只看这次发送之后的输出
        synchronized(s.buffer) { s.buffer.setLength(0) }
        val payload = text + if (submit) "\n" else ""
        s.process.outputStream.write(payload.toByteArray(Charsets.UTF_8))
        s.process.outputStream.flush()
        // dsh 的 startSend 语义是「等到命令跑完/静默」。这里用短轮询近似，
        // 不假装能精确判断命令结束 —— 3 秒内输出不再变化就返回。
        val deadline = System.currentTimeMillis() + 3_000
        var last = ""
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(120)
            val cur = synchronized(s.buffer) { s.buffer.toString() }
            if (cur == last && cur.isNotEmpty()) break
            last = cur
        }
        return buildJsonObject {
            put("delta", last)
            put("text", last)
        }
    }

    private fun readTerminal(pluginId: String, id: String, offset: Int, count: Int): JsonElement {
        val s = findTerm(pluginId, id)
        val all = synchronized(s.buffer) { s.buffer.toString() }.lines()
        val total = all.size
        // offset 是「距最新行的偏移」，与 dsh 的语义一致。
        val end = (total - offset).coerceIn(0, total)
        val begin = (end - count).coerceAtLeast(0)
        return buildJsonObject {
            put("text", all.subList(begin, end).joinToString("\n"))
            put("totalLines", total)
            put("lineBegin", begin)
            put("lineEnd", end)
            put("truncated", begin > 0)
        }
    }

    private fun killTerminal(pluginId: String, id: String): JsonElement {
        val s = findTerm(pluginId, id)
        s.closed = true
        terminals.remove(id)
        runCatching { s.process.destroy() }
        return buildJsonObject { put("closed", true) }
    }

    private fun signalTerminal(pluginId: String, id: String, sig: String): JsonElement {
        val s = findTerm(pluginId, id)
        when (sig.uppercase().removePrefix("SIG")) {
            "INT", "2" -> runCatching { s.process.destroy() }
            "TERM", "15" -> runCatching { s.process.destroy() }
            "KILL", "9" -> runCatching { s.process.destroyForcibly() }
            else -> throw IllegalStateException("不支持的信号: " + sig)
        }
        return buildJsonObject { put("delivered", true) }
    }

    /** 插件卸载时把它名下的终端全关掉（进程不关就是泄漏）。 */
    fun releasePlugin(pluginId: String) {
        for (s in terminals.values.filter { it.owner.startsWith(pluginId) }) {
            s.closed = true
            terminals.remove(s.id)
            runCatching { s.process.destroy() }
        }
    }

    // ───────────────────────── fs 越界保护 ─────────────────────────

    /**
     * 把插件给的路径解析成真实文件，并**挡住越界**。
     *
     * 只允许应用私有目录（filesDir 及其子目录）。绝对路径落在外面一律拒绝 ——
     * 插件不该借 fs 服务读到别的 App 数据或系统文件。相对路径按 filesDir 解析。
     */
    private fun safeFile(context: Context, raw: String): File {
        if (raw.isBlank()) throw IllegalArgumentException("路径为空")
        if (raw.contains("..")) throw IllegalArgumentException("路径不允许包含 ..: " + raw)
        val root = context.filesDir.canonicalFile
        val f = if (raw.startsWith("/")) File(raw).canonicalFile else File(root, raw).canonicalFile
        val rootPath = root.path + File.separator
        if (f.path != root.path && !f.path.startsWith(rootPath)) {
            throw IllegalArgumentException("路径越界（只允许应用私有目录）: " + raw)
        }
        return f
    }

    // ───────────────────────── 子智能体 ─────────────────────────

    /**
     * 列出某个父会话下的子会话。
     *
     * 数据源是**进程内的 AgentTaskRegistry**，不是磁盘目录。
     *
     * 原来读 filesDir 下的 subagent 目录（按 .json 逐个解析）—— 那个目录根本不存在，
     * 于是永远返回空列表。插件据此判断「注册表可用但没子会话」，看起来一切正常，
     * 实际上并发控制永远是 0，等于没有。
     *
     * 现在直接问真正知道答案的那一方：AgentTaskRegistry.listByParent。
     * 它按父会话过滤（父 A 派出去的活不会出现在父 B 的清单里）。
     */
    private fun listChildren(context: Context, parent: String): JsonElement {
        val rows = ArrayList<JsonObject>()
        runCatching {
            val tasks = if (parent.isBlank()) {
                com.mcp.agent.AgentTaskRegistry.list()
            } else {
                com.mcp.agent.AgentTaskRegistry.listByParent(parent)
            }
            for (t in tasks) {
                rows.add(
                    buildJsonObject {
                        // dsh 的 SubagentCatalogEntry 用 id / kind / activity / label。
                        put("id", t.subSessionId ?: ("task-" + t.id))
                        put("kind", "child")
                        // activity 只有 running 才会被并发控制算进去，所以只认 RUNNING/PENDING。
                        put(
                            "activity",
                            when (t.status) {
                                com.mcp.agent.AgentTaskStatus.RUNNING -> "running"
                                com.mcp.agent.AgentTaskStatus.PENDING -> "pending"
                                com.mcp.agent.AgentTaskStatus.DONE -> "done"
                                com.mcp.agent.AgentTaskStatus.FAILED -> "failed"
                                com.mcp.agent.AgentTaskStatus.CANCELLED -> "cancelled"
                                com.mcp.agent.AgentTaskStatus.SKIPPED -> "skipped"
                            },
                        )
                        put("label", t.label ?: t.task.take(60))
                        put("depth", t.depth)
                        put("parent", t.parentSessionId)
                    },
                )
            }
        }.onFailure { e ->
            // 读注册表失败要让插件知道（它会退化成「按预留计数」），不能静默返回空。
            LogStore.w(TAG, "列子会话失败: " + (e.message ?: e.javaClass.simpleName))
            throw e
        }
        return buildJsonObject { put("entries", JsonArray(rows)) }
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
