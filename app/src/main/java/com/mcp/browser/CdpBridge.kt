package com.mcp.browser

import android.content.Context
import com.mcp.LogStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 原生 CDP 通道（root）。
 *
 * 为什么需要它：WebView 的 devtools 端点是 abstract unix socket
 * （`@webview_devtools_remote_<pid>`），普通 App 进程连不上；设备 root 后可以。
 * 本类负责把那个 socket 转发成本地 TCP 端口，并提供「发一条 CDP 命令」的最小实现。
 *
 * 实测得出的两个必须条件（别改）：
 *  1. CDP 的 HTTP 端点要带 `Host` 与 `User-Agent` 头，否则返回空响应；
 *  2. 转发要在 root 侧做（普通进程连 abstract socket 会 ENOENT）。
 *
 * 转发实现是一个跑在 PRoot rootfs 里的 Python 脚本（用 chroot 执行，socat 的
 * ABSTRACT-CONNECT 在该内核下不可用）。它随首次调用拉起，之后常驻。
 */
object CdpBridge {

    private const val TAG = "CdpBridge"
    const val PORT = 9225

    /**
     * rootfs 路径：**必须**从 ProotEnvironment 取，不要硬编码版本号。
     *
     * 曾经写死成 "debian-trixie-pd-v4.29.0"，换设备/升级 rootfs 版本后转发直接失效，
     * 而且失败信息只是「找不到 python3」，排查成本极高。单一事实源见 AGENTS.md §1.2。
     */
    private fun rootfsOf(context: Context): String = com.mcp.ProotEnvironment.rootfsDir(context).absolutePath

    @Volatile private var started = false
    private val ensuring = AtomicBoolean(false)

    /**
     * 确保转发可用：端口已监听就直接返回 null；否则拉起转发进程并等待就绪。
     *
     * @return null 表示可用；非 null 是失败原因（面向模型/用户的中文说明）
     */
    /**
 * 端口活着不代表能用：App 进程重启后 pid 变了，旧转发还在监听同一端口，
 * 但它连的是已消失的 abstract socket，请求会静默失败（表现为 target 一个都没有）。
 * 所以这里比对 pidfile，pid 不一致就杀掉旧转发重启。
 */
fun ensureRunning(context: Context): String? {
    val myPid = android.os.Process.myPid().toString()
    val pidFile = File(rootfsOf(context), "tmp/webview_cdp.pid")
    val recorded = runCatching { pidFile.readText().trim() }.getOrDefault("")
    if (portAlive()) {
        if (recorded == myPid) { started = true; return null }
        LogStore.w(TAG, "转发端口存活但 pid 不匹配（记录=" + recorded + "，当前=" + myPid + "），重启转发")
        killStaleBridge()
    }
        if (!ensuring.compareAndSet(false, true)) {
            // 另一个线程正在拉起：给它最多 8 秒
            repeat(80) {
                Thread.sleep(100)
                if (portAlive()) { ensuring.set(false); return null }
            }
            ensuring.set(false)
            return "转发进程启动超时"
        }
        try {
            val script = File(context.filesDir, "cdp_bridge.py")
            if (!script.exists()) {
                script.parentFile?.mkdirs()
                script.writeText(BRIDGE_SCRIPT)
            }
            // 拷进 rootfs（chroot 后才看得到）
            val rootfs = rootfsOf(context)
            val inner = File(rootfs, "tmp/cdp_bridge.py")
            runCatching { inner.parentFile?.mkdirs() }
            // **每次启动都覆盖**：早期版本用「长度不同才覆盖」做缓存，结果脚本逻辑修好后
            // 长度恰好相同就继续跑旧脚本，排查时以为改动没生效。转发脚本是启动期一次性
            // 写入，覆盖成本可以忽略，正确性优先。
            script.copyTo(inner, overwrite = true)
            val pidName = android.os.Process.myPid().toString()
            // 把 pid 写进 rootfs 内的文件：chroot 里没有 /proc、也没有 pidof，
            // 转发脚本只能靠这个文件知道该连哪个 abstract socket。
            runCatching { File(rootfs, "tmp/webview_cdp.pid").writeText(pidName) }
                .onFailure { LogStore.w(TAG, "写 pid 文件失败: " + (it.message ?: "?")) }
            val cmd = arrayOf(
                "su", "-M", "-c",
                "chroot " + rootfs + " /usr/bin/python3 /tmp/cdp_bridge.py " + PORT + " " + pidName
            )
            val p = ProcessBuilder(*cmd)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(File(context.filesDir, "cdp_bridge.log")))
                .start()
            // 等端口就绪（最多 10 秒）
            repeat(100) {
                Thread.sleep(100)
                if (portAlive()) {
                    started = true
                    LogStore.i(TAG, "CDP 转发已就绪：127.0.0.1:$PORT → webview pid " + pidName)
                    return null
                }
            }
            return "转发进程未能在 10 秒内监听端口（见 files/cdp_bridge.log；通常是 root 未授权或 rootfs 缺 python3）"
        } catch (e: Exception) {
            LogStore.e(TAG, "启动 CDP 转发失败: ${e.stackTraceToString()}")
            return "启动转发失败：" + (e.message ?: e.javaClass.simpleName)
        } finally {
            ensuring.set(false)
        }
    }

    private fun portAlive(): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", PORT), 300) }
        true
    } catch (e: Exception) {
        false
    }

    /** 拉取 /json/list，返回与 [url] 匹配（前缀相等/包含）的 target id。 */
    /**
     * 在 CDP 的 target 列表里挑一个页面会话。
     *
     * 匹配顺序（**别简化成只看 url ==**）：
     *  1. URL 完整相等；
     *  2. URL 包含（前 60 字符）；
     *  3. 标题里带「浏览器」——内嵌浏览器 Tab 用的起始页标题就叫这个；
     *  4. 第一个 http(s) 页面；
     *  5. 第一个 page。
     *
     * 为什么需要 3/4/5：App 里同时存在多个 WebView（聊天页 chat.html、浏览器起始页、
     * 用户打开的网站）。浏览器 Tab 刚打开时它的 target 可能标题为空、URL 还是
     * about:blank 或 file:///android_asset/browser_home.html，只按 url 匹配会**一个都选不中**，
     * 表现为「browser_cdp 报没找到 target」——而链路其实是通的。
     */
    fun findTargetId(url: String): String? {
        val body = httpGet("/json/list")
        if (body.isNullOrBlank()) {
            LogStore.w(TAG, "findTargetId: /json/list 无响应（转发端口 " + PORT + " 可能连到失效 pid）")
            return null
        }
        val list = runCatching { Json.parseToJsonElement(body) }
            .getOrNull() as? kotlinx.serialization.json.JsonArray ?: return null
        val all = list.mapNotNull { it as? JsonObject }
            .filter { it["type"]?.jsonPrimitive?.contentOrNull == "page" }
        fun u(o: JsonObject) = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        fun t(o: JsonObject) = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty()

        // 剔除**空白页**：URL 和标题都为空的 target 是没有意义的页面
        // （通常是刚创建、已被销毁、或 about:blank 的 WebView）。
        //
        // 为什么必须剔除：连上这种 target 握手会成功，但页面没有 JS 运行环境，
        // Runtime.evaluate / DOM.getDocument 这类命令**永不返回**——表现为读超时。
        // 曾经因为它排在列表第一位（兜底「取第一个 page」），导致所有页面级命令假死，
        // 而 Browser.getVersion / Page.getNavigationHistory 却“正常”，极难定位。
        val pages = all.filter { u(it).isNotBlank() || t(it).isNotBlank() }
        if (pages.isEmpty()) {
            LogStore.w(TAG, "findTargetId: 只有空白页 target（共 " + all.size + " 个），无可操作页面")
            return null
        }

        val hit = pages.firstOrNull { url.isNotEmpty() && u(it) == url }
            ?: pages.firstOrNull { url.isNotEmpty() && u(it).contains(url.take(60)) }
            ?: pages.firstOrNull { t(it).contains("浏览器") }
            ?: pages.firstOrNull { u(it).startsWith("http") }
            ?: pages.first()
        return fullTargetId(hit)
    }

    /**
     * 从 /json/list 的一条记录里取**完整** target id。
     *
     * 为什么不能直接用 id 字段：/json/list 返回的 id 是 16 位前缀，
     * 而 /devtools/page/<id> 只认完整 id。用前缀会得到
     * "No such target id: ..."（WebSocket 握手 500），表现为
     * 「Browser.getVersion 能通、所有页面级命令全失败」——这个坑踩过。
     *
     * 完整 id 在 webSocketDebuggerUrl 的最后一段。
     */
    private fun fullTargetId(o: JsonObject): String? {
        val ws = o["webSocketDebuggerUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (ws.isNotBlank()) {
            val tail = ws.substringAfterLast('/')
            if (tail.isNotBlank()) return tail
        }
        return o["id"]?.jsonPrimitive?.contentOrNull
    }

    /** 发一条 CDP 命令（一次性 WebSocket 会话：握手 → 发送 → 读回 id 匹配的响应 → 关闭）。 */
    fun sendCommand(targetId: String, method: String, paramsJson: String, timeoutMs: Long): String {
        Socket().use { sock ->
            sock.connect(InetSocketAddress("127.0.0.1", PORT), 3000)
            sock.soTimeout = timeoutMs.toInt()
            val ins = sock.getInputStream()
            val outs = sock.getOutputStream()
            val key = java.util.Base64.getEncoder().encodeToString("0123456789abcdef".toByteArray())
            val path = "/devtools/page/" + targetId
            val handshake = "GET " + path + " HTTP/1.1\r\n" +
                "Host: localhost:" + PORT + "\r\n" +
                "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n\r\n"
            outs.write(handshake.toByteArray()); outs.flush()
            val head = readUntil(ins, "\r\n\r\n".toByteArray())
            if (!String(head).contains("101")) {
                throw IllegalStateException("WebSocket 握手失败：" + String(head).take(160))
            }
            // ── 先按域 enable，再发真正的命令 ──
            //
            // 为什么必须这么做：Android WebView 的 devtools 端点要求先启用域，
            // 否则该域的方法**静默排队、永不返回**（表现为读超时）。
            // 实测：Runtime.evaluate 前不 enable → 超时；enable 后立即返回 1+1=2。
            // 这条坑排查了很久，别再删掉。
            val domain = method.substringBefore('.')
            val enableMethod = domain + ".enable"
            if (method != enableMethod && domain in ENABLE_DOMAINS) {
                runCatching {
                    wsSend(outs, "{\"id\":0,\"method\":\"" + enableMethod + "\",\"params\":{}}")
                    // 等 enable 的响应（id=0）；失败也不阻断主命令
                    val dl = System.currentTimeMillis() + 3000
                    while (System.currentTimeMillis() < dl) {
                        val f = wsReadFrame(ins) ?: break
                        if (f.opcode == 0x9) { wsSendControl(outs, 0xA, f.payload); continue }
                        if (f.opcode == 0x8) break
                        if (f.opcode != 0x1 && f.opcode != 0x0) continue
                        val o = runCatching {
                            Json.parseToJsonElement(String(f.payload)).jsonObject
                        }.getOrNull() ?: continue
                        if (o["id"]?.jsonPrimitive?.contentOrNull == "0") break
                    }
                }
            }
            val params = if (paramsJson.isBlank()) "{}" else paramsJson
            wsSend(outs, "{\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}")
            // 读到 id=1 的响应为止。要点（都是实机踩出来的）：
            //  1. 服务端会先推事件帧（无 id），跳过即可；
            //  2. 控制帧（Ping/Close）必须处理，否则读循环挂到 socket 超时；
            //  3. 分片消息（FIN=false）要累积，不能把半截 JSON 当完整响应。
            val chunks = StringBuilder()
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val frame = wsReadFrame(ins) ?: break
                when (frame.opcode) {
                    0x9 -> { wsSendControl(outs, 0xA, frame.payload); continue }
                    0xA -> continue
                    0x8 -> throw IllegalStateException("CDP 关闭了 WebSocket 连接")
                    0x1, 0x0 -> {
                        chunks.append(String(frame.payload))
                        if (!frame.fin) continue
                        val msg = chunks.toString()
                        chunks.setLength(0)
                        val obj = runCatching { Json.parseToJsonElement(msg).jsonObject }.getOrNull() ?: continue
                        if (obj["id"]?.jsonPrimitive?.contentOrNull == "1") {
                            val err = obj["error"]
                            if (err != null) throw IllegalStateException("CDP 返回错误：" + err.toString())
                            return obj["result"]?.toString() ?: "{}"
                        }
                    }
                    else -> continue
                }
            }
            throw IllegalStateException("等待 CDP 响应超时（" + timeoutMs + "ms）")
        }
    }

    private fun readUntil(ins: InputStream, delim: ByteArray): ByteArray {
        val buf = java.io.ByteArrayOutputStream()
        var match = 0
        while (true) {
            val b = ins.read()
            if (b < 0) break
            buf.write(b)
            if (b.toByte() == delim[match]) {
                match++
                if (match == delim.size) break
            } else {
                match = if (b.toByte() == delim[0]) 1 else 0
            }
        }
        return buf.toByteArray()
    }

    private fun wsSend(outs: OutputStream, text: String) {
        val data = text.toByteArray()
        val header = java.io.ByteArrayOutputStream()
        header.write(0x81)
        val n = data.size
        if (n < 126) {
            header.write(0x80 or n)
        } else if (n < 65536) {
            header.write(0x80 or 126); header.write((n shr 8) and 0xFF); header.write(n and 0xFF)
        } else {
            header.write(0x80 or 127)
            for (i in 7 downTo 0) header.write(((n.toLong() shr (8 * i)) and 0xFF).toInt())
        }
        val mask = byteArrayOf(1, 2, 3, 4)
        header.write(mask)
        val masked = ByteArray(n) { (data[it].toInt() xor mask[it % 4].toInt()).toByte() }
        outs.write(header.toByteArray()); outs.write(masked); outs.flush()
    }

    /**
     * 需要前置 <Domain>.enable 的域。
     *
     * WebView 的 devtools 端点对未启用的域**不返回任何响应**（连错误都没有），
     * 只在超时后表现为"读超时"。这份名单是实测确认过的域集合。
     */
    private val ENABLE_DOMAINS = setOf(
        "Runtime", "Page", "DOM", "Network", "Log", "Debugger",
        "Profiler", "Emulation", "CSS", "Overlay", "Accessibility",
    )

    /** 一帧 WebSocket 的结构：opcode 区分数据/控制帧，fin 表示是否消息结尾。 */
    private class WsFrame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    /**
     * 读一帧。与旧版的区别：旧版只把头两字节当「长度」读，不区分 opcode，
     * 于是 Ping/Close 控制帧被当成数据帧塞进 JSON 解析 → 解析失败 → 继续读 → 卡死。
     */
    private fun wsReadFrame(ins: InputStream): WsFrame? {
        val h = ByteArray(2)
        if (readFully(ins, h) < 2) return null
        val fin = (h[0].toInt() and 0x80) != 0
        val opcode = h[0].toInt() and 0x0F
        var len = (h[1].toInt() and 0x7F)
        if (len == 126) {
            val b = ByteArray(2)
            if (readFully(ins, b) < 2) return null
            len = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
        } else if (len == 127) {
            val b = ByteArray(8)
            if (readFully(ins, b) < 8) return null
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (b[i].toLong() and 0xFF)
            len = v.toInt()
        }
        val payload = ByteArray(len)
        val read = readFully(ins, payload)
        return WsFrame(fin, opcode, payload.copyOf(read))
    }

    /** 读满 [buf]（要么填满要么 EOF）。 */
    private fun readFully(ins: InputStream, buf: ByteArray): Int {
        var read = 0
        while (read < buf.size) {
            val n = runCatching { ins.read(buf, read, buf.size - read) }.getOrElse { -1 }
            if (n <= 0) break
            read += n
        }
        return read
    }

    /** 发一帧控制帧（Ping/Pong/Close），载荷可为空。 */
    private fun wsSendControl(outs: OutputStream, opcode: Int, payload: ByteArray) {
        val data = payload.take(125).toByteArray()
        val mask = byteArrayOf(1, 2, 3, 4)
        val header = java.io.ByteArrayOutputStream()
        header.write(0x80 or opcode)
        header.write(0x80 or data.size)
        header.write(mask)
        val masked = ByteArray(data.size) { i -> (data[i].toInt() xor mask[i % 4].toInt()).toByte() }
        outs.write(header.toByteArray())
        outs.write(masked)
        outs.flush()
    }

    private fun httpGet(path: String): String? = try {
        Socket().use { sock ->
            sock.connect(InetSocketAddress("127.0.0.1", PORT), 3000)
            sock.soTimeout = 8000
            val outs = sock.getOutputStream()
            outs.write(("GET " + path + " HTTP/1.1\r\nHost: localhost:" + PORT +
                "\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n").toByteArray())
            outs.flush()
            // 先读头、再按 Content-Length 读体。
            // 早期写法用 readBytes() 读整条流，对**长连接/分块响应**会一直阻塞到超时，
            // 表现为 httpGet 返回 null → findTargetId 报「没找到 target」，
            // 而链路其实是通的（手动用 Python 请求同端口有数据）。
            val ins = sock.getInputStream()
            val head = String(readUntil(ins, "\r\n\r\n".toByteArray()))
            val cl = Regex("(?i)content-length:\\s*(\\d+)").find(head)
                ?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (cl == null) return@use ""   // chunked 或不带长度：目标接口都是定长 JSON，返回空让上层兜底
            val body = ByteArray(cl)
            var read = 0
            while (read < cl) {
                val n = ins.read(body, read, cl - read)
                if (n <= 0) break
                read += n
            }
            String(body, 0, read)
        }
    } catch (e: Exception) {
        LogStore.w(TAG, "httpGet 失败: " + (e.message ?: e.javaClass.simpleName))
        null
    }

    /**
 * 杀掉遗留转发进程。按脚本名 pkill：转发由 su -M chroot 拉起，
 * 宿主侧进程名是 python3，拿不到稳定 pid 归属；脚本名是唯一可靠标识。
 */
private fun killStaleBridge() {
    runCatching {
        ProcessBuilder("su", "-M", "-c", "pkill -f cdp_bridge.py").start()
            .waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
    }
    repeat(20) {
        Thread.sleep(100)
        if (!portAlive()) return
    }
}

    /** 跑在 rootfs 里的转发脚本（chroot 后执行）。参数：端口、App pid。 */
    private const val BRIDGE_SCRIPT = """
import socket, sys, threading
PORT = int(sys.argv[1])
# abstract socket 名必须以 NUL 开头：源文本写 \x00（raw string 里保持单个反斜杠），
# 写成 chr(92) 或双反斜杠都会拼出字面字符，connect 直接 ENOENT
TARGET = ("\x00webview_devtools_remote_" + sys.argv[2]).encode()

def pipe(a, b):
    try:
        while True:
            d = a.recv(65536)
            if not d: break
            b.sendall(d)
    except Exception:
        pass
    finally:
        for s in (a, b):
            try: s.shutdown(socket.SHUT_RDWR)
            except Exception: pass

def handle(c):
    try:
        u = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        u.settimeout(300)
        u.connect(TARGET)
        threading.Thread(target=pipe, args=(c, u), daemon=True).start()
        pipe(u, c)
    except Exception as e:
        print("handle err: " + repr(e), flush=True)
    finally:
        try: c.close()
        except Exception: pass

srv = socket.socket()
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("127.0.0.1", PORT))
srv.listen(64)
print("listening " + str(PORT), flush=True)
while True:
    conn, _ = srv.accept()
    threading.Thread(target=handle, args=(conn,), daemon=True).start()
"""
}
