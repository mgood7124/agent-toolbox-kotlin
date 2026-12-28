package com.mcp.composition.plugin
    
    import com.mcp.LogStore
    import com.mcp.serialization.McpJson
    import java.io.BufferedReader
    import java.io.File
    import java.io.InputStreamReader
    import java.util.concurrent.CountDownLatch
    import java.util.concurrent.TimeUnit
    import java.util.concurrent.atomic.AtomicLong
    import kotlinx.serialization.json.JsonArray
    import kotlinx.serialization.json.JsonObject
    import kotlinx.serialization.json.buildJsonObject
    import kotlinx.serialization.json.contentOrNull
    import kotlinx.serialization.json.jsonArray
    import kotlinx.serialization.json.jsonObject
    import kotlinx.serialization.json.jsonPrimitive
    import kotlinx.serialization.json.put
    
    /** 桥接失败。调用方要把原因给模型看，不能吞。 */
    class DshBridgeException(message: String) : Exception(message)
    
    /**
     * 让一个**真实的 dsh 插件**在 Android 上跑起来。
     *
     * ## 为什么这可行（不是猜测，已实测）
     *
     * dsh 插件是 ESM 模块，导出三个东西：`name` / `inject` / `apply(ctx, config)`。
     * 它并不依赖 dsh 宿主的二进制，只依赖 `ctx` 上那几个服务。于是只要给它一个
     * **长得像 Cordis 的 ctx**，它就能 apply 并把工具注册进来 ——
     * 实测 `dsh-tool-working-directory` / `dsh-tool-terminal` / `dsh-tool-ralph` /
     * `dsh-tool-session-query` 四个包都能加载出工具定义。
     *
     * ## 为什么是长活进程
     *
     * dsh 工具有状态：`terminal_open` 先开会话，`terminal_send` 再往里写。
     * 一次一跑（每次重新 import）会让第二次调用找不到那个会话。所以进程只起一次，
     * 之后靠 NDJSON 逐条接活。
     *
     * ## 协议（与 assets/dsh/dsh_host.mjs 一一对应）
     *
     * 请求一行一条：
     * ```text
     * {"id":1,"call":"list"}
     * {"id":2,"call":"invoke","tool":"terminal_open","args":{},"session":"s1"}
     * {"id":3,"call":"dispose"}
     * ```
     *
     * 答复一行一条：`{"id":1,"ok":true,"result":...}` 或 `{"id":1,"ok":false,"error":"..."}`。
     *
     * **必须串行**：读答复按 id 配对，两条请求并发会让答复顺序错乱，
     * 表现是「A 工具返回了 B 工具的结果」。这里用一把锁 + 单线程读保证顺序；
     * 宿主脚本内部也做了同样的事（双保险，因为脚本单独也能被别人调用）。
     *
     * ## 缺服务怎么办
     *
     * 插件 `inject` 里有本机没有的服务（`terminals` / `workingDirectory` …）时，
     * 垫片给的是「万物皆可」的桩：apply 不会崩，但真正依赖那个服务的工具调用会拿到空结果。
     * 这不叫「假装它能用」—— [services] 会把 inject 原样报出来，插件详情页据此提示
     * 「这个插件需要 X，本机没有」。用户看到的是「工具返回空」，不是「插件加载失败」。
     */
    class DshPluginBridge(
        private val pluginId: String,
        /** dsh 包目录（含 lib/index.js 与 package.json）。 */
        private val moduleDir: File,
        /** 垫片脚本（assets/dsh/dsh_host.mjs 落到文件系统后的路径）。 */
        private val hostScript: File,
        /** 要加载的入口（相对包根，如 lib/index.js 或 lib/redteam/tools.js）。 */
        private val entry: String = "lib/index.js",
        private val interpreter: String = "node",
        private val startupTimeoutMs: Long = 30_000,
        /**
         * 起进程的方式。生产实现走 [com.mcp.ProotEnvironment]（node 装在 guest 里）；
         * 单测可以传一个直接在宿主机起 node 的版本。
         *
         * 参数：(垫片脚本, dsh 包目录) → 已启动的 Process。
         */
        private val launcher: (File, File, String) -> Process,
    ) {
    
        private var process: Process? = null

        /**
         * 反向调用的处理器：垫片要 terminals / fs / subagents 时走这里。
         *
         * 由 [DshRuntime] 在建桥时注入（它知道 Context 与 PRoot）。
         * 返回 null 表示这个 method 没实现 —— 垫片会收到明确错误，不会静默拿到空。
         */
        var hostHandler: ((String, JsonObject) -> kotlinx.serialization.json.JsonElement?)? = null
        private var reader: BufferedReader? = null
        private val nextId = AtomicLong(1)
        private val lock = Any()
    
        /** 插件声明的 inject 列表（apply 成功后由垫片报回）。 */
        @Volatile
        var services: List<String> = emptyList()
            private set
    
        @Volatile
        var pluginName: String? = null
            private set
    
        /** apply 阶段是否报错。非空说明插件加载了但没注册出工具（原因原样保留）。 */
        @Volatile
        var applyError: String? = null
            private set

        /**
         * 插件注册到系统提示词里的段（`ctx.systemPrompt.section`）。
         *
         * dsh 的契约：name / order / text，按 order 升序拼接。
         * 垫片真的记了账（不是空壳），宿主负责把它们送进本地提示词组装器 ——
         * 插件说「我的规矩要进提示词」，这才真的进得去。
         */
        @Volatile
        var promptSections: List<PromptSection> = emptyList()
            private set

        /** 插件注册的动态上下文（对模型呈现为 user 角色快照）。 */
        @Volatile
        var promptContexts: List<PromptSection> = emptyList()
            private set

        /**
         * 插件订阅的事件。
         *
         * [wired] 是**如实**的：只有工具管线那四个本机真的会触发；
         * 其余（subagent/end、agent/pre-step …）本机没有对应阶段，订了也不会响。
         * 不标出来等于让插件作者以为自己在收事件。
         */
        @Volatile
        var events: List<EventBinding> = emptyList()
            private set

        /** 钩子执行期的异常（最近 20 条）：失败不能静默消失。 */
        @Volatile
        var hookErrors: List<String> = emptyList()
            private set

        /**
         * 插件通过 ctx.webServer.register 注册的回环路由（垫片 list 的 web 段报回来）。
         * 例如 dsh-purge 的 `exact /redteam/api` —— 面板的攻防数据全靠它。
         */
        @Volatile
        var webRoutes: List<WebRoute> = emptyList()
            private set

        /** 垫片里那个只监听 127.0.0.1 的 HTTP 服务的端口；0 = 还没监听上 / 没有路由。 */
        @Volatile
        var webPort: Int = 0
            private set

        /** 一条 HTTP 路由：kind 为 exact（全等）或 prefix（前缀）。 */
        data class WebRoute(val kind: String, val path: String)

        /** 一段提示词（段与上下文共用一个形状）。 */
        data class PromptSection(val name: String, val order: Int, val text: String)

        /** 一条事件订阅。 */
        data class EventBinding(val name: String, val handlers: Int, val wired: Boolean)
    
        fun isRunning(): Boolean = process?.isAlive == true
    
        /**
         * 起进程并等它就绪。**幂等**：已在跑就直接返回。
         *
         * @throws DshBridgeException 进程起不来 / 30 秒内没有 ready 行 / 插件目录不对
         */
        fun start() {
            synchronized(lock) {
                if (isRunning()) return
                if (!File(moduleDir, "lib/index.js").isFile) {
                    throw DshBridgeException("不是可加载的 dsh 包（缺 lib/index.js）: " + moduleDir.absolutePath)
                }
                if (!hostScript.isFile) {
                    throw DshBridgeException("dsh 垫片脚本不存在: " + hostScript.absolutePath)
                }
                // ⚠️ **必须经 PRoot 起**：Android 进程里没有 node 可执行文件，
                // 它装在 Debian guest 的 /usr/local/bin。直接 ProcessBuilder("node", ...)
                // 只会得到 Cannot run program "node"。
                // 启动器由调用方注入（生产走 ProotEnvironment，测试可换）。
                val proc = try {
                    launcher(hostScript, moduleDir, entry)
                } catch (e: Exception) {
                    throw DshBridgeException("起不动 $interpreter（PRoot 里没装 Node？）: " + (e.message ?: ""))
                }
                process = proc
                reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
                // 垫片的 stderr 单独抽干：不读会把它阻塞在写满的管道上（表现为「插件卡住」）。
                val errReader = BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8))
                Thread({
                    runCatching {
                        errReader.lineSequence().forEach { line ->
                            if (line.isNotBlank()) LogStore.w("DSH", "[" + pluginId + "] " + line.take(500))
                        }
                    }
                }, "dsh-stderr-" + pluginId).apply { isDaemon = true }.start()
    
                // 等 id=0 的就绪行。用 latch + 阻塞队列式读：垫片先打 ready 再处理请求，
                // 所以这一行一定在最前面。
                // ⚠️ 不能假设「第一行就是就绪行」。
                //
                // 进程的 stderr 被合并进了 stdout（redirectErrorStream），而插件在 import
                // 阶段就可能往 stderr 打日志 —— 于是首行是普通文本，不是 JSON。
                // 原先的逻辑在这里直接抛「就绪行不是 JSON」，把那句日志当成失败原因，
                // 真机上表现为「插件加载失败：就绪行不是 JSON: [xxx] 未定位到宿主目录…」，
                // 而插件其实好好的。
                //
                // 现在的判定：跳过不是 JSON 的行（记下来备查），直到看见 id=0 的那行。
                val deadline = System.currentTimeMillis() + startupTimeoutMs
                var ready: JsonObject? = null
                val noise = ArrayList<String>()
                while (System.currentTimeMillis() < deadline) {
                    val line = readLineWithTimeout(deadline - System.currentTimeMillis()) ?: break
                    val obj = runCatching { McpJson.parseToJsonElement(line).jsonObject }.getOrNull()
                    if (obj == null || obj["id"]?.jsonPrimitive?.contentOrNull != "0") {
                        if (line.isNotBlank()) noise.add(line.take(200))
                        continue
                    }
                    ready = obj
                    break
                }
                if (ready == null) {
                    // node 缺失要直说（2026-12 用户报：别的手机装完插件，只看到「垫片 30 秒内没有
                    // 报就绪（输出: exec: node: not found）」—— 真实原因埋在噪音里，用户不知道
                    // 要装 node）。这里从输出里认出来，换成可操作的错误文案。
                    val nodeMissing = noise.any { it.contains("node: not found") || it.contains("node: command not found") }
                    if (nodeMissing) {
                        throw DshBridgeException(
                            "dsh 插件需要 Node.js，但 PRoot 里没有 node（exec: node: not found）。" +
                                "请先安装：apt-get update && apt-get install -y nodejs（或装 Node 22：" +
                                "curl -fsSL https://deb.nodesource.com/setup_22.x | bash - && apt-get install -y nodejs）",
                        )
                    }
                    throw DshBridgeException(
                        "垫片 " + (startupTimeoutMs / 1000) + " 秒内没有报就绪" +
                            (if (noise.isEmpty()) "" else "（输出: " + noise.takeLast(3).joinToString(" | ") + "）"),
                    )
                }
                if (ready["ok"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() != true) {
                    throw DshBridgeException(ready["error"]?.jsonPrimitive?.contentOrNull ?: "垫片报错")
                }
                val info = runCatching { ready["result"]!!.jsonObject }.getOrNull()
                pluginName = info?.get("name")?.jsonPrimitive?.contentOrNull
                services = runCatching {
                    info?.get("inject")?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
                }.getOrNull() ?: emptyList()
                LogStore.i("DSH", "dsh 插件已就绪: " + pluginId + " name=" + pluginName + " inject=" + services)
            }
        }
    
        /**
         * 主动给垫片推一个事件（宿主触发的，不是插件管线）。
         *
         * 用于 subagent/start、subagent/end 这类：宿主才是知道它们何时发生的一方。
         * 垫片收到后派给它注册过的 handler。没有订阅者也没关系（垫片会忽略）。
         *
         * **不等答复**：事件是广播，插件里谁抛错都不该影响子智能体结算。
         */
        fun emitEvent(event: String, payload: JsonObject) {
            synchronized(lock) {
                if (!isRunning()) return
                val line = buildJsonObject {
                    put("call", "__hostEvent")
                    put("event", event)
                    put("payload", payload)
                }
                runCatching {
                    process?.outputStream?.let { out ->
                        out.write((line.toString() + "\n").toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                }.onFailure { e -> LogStore.w("DSH", "推送事件失败 " + event + ": " + (e.message ?: "")) }
            }
        }

        /** 把 [sections] 那种 JSON 数组解析成 [PromptSection] 列表；形状不对就返回空。 */
        private fun parseSections(el: kotlinx.serialization.json.JsonElement?): List<PromptSection> {
            if (el == null) return emptyList()
            return runCatching {
                el.jsonArray.mapNotNull { item ->
                    val o = runCatching { item.jsonObject }.getOrNull() ?: return@mapNotNull null
                    val name = o["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val text = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (text.isBlank()) return@mapNotNull null
                    PromptSection(
                        name = name,
                        order = o["order"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
                        text = text,
                    )
                }
            }.getOrElse { emptyList() }
        }

        /** 拉一次工具清单（垫片会把 parameters 的 JSON Schema 原样带回来）。 */
        fun listTools(): List<JsonObject> {
            // call 现在返回 result 的原值，list 的 result 一定是个对象，这里再取 jsonObject。
            val result = call(buildJsonObject { put("call", "list") })
                ?.let { runCatching { it.jsonObject }.getOrNull() } ?: JsonObject(emptyMap())
            applyError = result["applyError"]?.jsonPrimitive?.contentOrNull
            pluginName = result["name"]?.jsonPrimitive?.contentOrNull ?: pluginName
            // 提示词段 / 上下文 / 事件：垫片如实报回来，这里原样收下。
            // 解析失败只丢那一项，不能因此让整份清单作废（否则一个字段坏了 = 插件消失）。
            promptSections = parseSections(result["prompt"]?.let { p -> runCatching { p.jsonObject }.getOrNull() }?.get("sections"))
            promptContexts = parseSections(result["prompt"]?.let { p -> runCatching { p.jsonObject }.getOrNull() }?.get("contexts"))
            events = runCatching {
                result["events"]?.jsonArray?.mapNotNull { el ->
                    val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
                    val n = o["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    EventBinding(
                        name = n,
                        handlers = o["handlers"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
                        wired = o["wired"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true,
                    )
                }.orEmpty()
            }.getOrElse { emptyList() }
            hookErrors = runCatching {
                result["hookErrors"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            }.getOrElse { emptyList() }
            services = runCatching {
                result["inject"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
            }.getOrNull() ?: services
            // 界面半侧的回环 HTTP 路由（ctx.webServer）：dsh-purge 的 /redteam/api 就在这。
            // 以前只读 tools/prompt/events，web 段被扔掉 —— 页面就永远找不到它，面板一片空。
            runCatching { result["web"]?.jsonObject }.getOrNull()?.let { web ->
                webPort = web["port"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                webRoutes = runCatching {
                    web["routes"]?.jsonArray?.mapNotNull { el ->
                        val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
                        val p = o["path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                        WebRoute(o["kind"]?.jsonPrimitive?.contentOrNull ?: "exact", p)
                    }
                }.getOrNull() ?: emptyList()
            }
            return runCatching { result["tools"]?.jsonArray?.map { it.jsonObject } }.getOrNull() ?: emptyList()
        }
    
        /**
         * 重新问一遍垫片要回环端口。
         *
         * 为什么不能只用 listTools 那一次的值：`server.listen()` 是异步的，垫片刚报 ready
         * 的那一刻端口还是 0（实测：第一次 list 拿到 0，过一会儿再 list 才有）。
         * 页面真正来取数是用户点开面板的时候 —— 那时进程早已监听好，重问一次必得。
         */
        fun refreshWebPort(): Int {
            runCatching { listTools() }
            return webPort
        }

        /** 调一个插件工具。返回 JSON（对象 / 数组 / 标量都原样包在 result 里）。 */
        fun invoke(tool: String, args: JsonObject, session: String? = null, timeoutMs: Long = 120_000): String {
            val reply = call(
                buildJsonObject {
                    put("call", "invoke")
                    put("tool", tool)
                    put("args", args)
                    if (!session.isNullOrBlank()) put("session", session)
                },
                timeoutMs,
            )
            // 垫片把工具输出放在 result 里（见 dsh_host.mjs 的 handle/invoke）。
            //
            // ⚠️ 这里原先读的是 reply["value"] —— 键名写错，于是**每个工具都返回 {}**。
            // 真机现象：engagement_open 返回 "{}"，但库里其实写进去了；
            // 因为不报错，肉眼看起来像「工具成功但没数据」，极难归因。
            val value = reply
            return when {
                value == null || value is kotlinx.serialization.json.JsonNull -> "{}"
                value is JsonObject || value is JsonArray -> value.toString()
                else -> value.jsonPrimitive.contentOrNull ?: value.toString()
            }
        }
    
        /**
         * 发一条请求、等它的答复。**串行**：整段在锁内，第二条要等第一条回完。
         *
         * 为什么不做并发：垫片是单线程队列、读答复又必须按 id 配对，
         * 并发只会把两边的假设同时打破，换来的是「偶发串结果」这种最难查的故障。
         * 工具调用本来就一次一条，串行没有实际损失。
         */
        private fun call(request: JsonObject, timeoutMs: Long = 60_000): kotlinx.serialization.json.JsonElement? {
            synchronized(lock) {
                if (!isRunning()) start()
                val id = nextId.getAndIncrement()
                val payload = buildJsonObject {
                    put("id", id)
                    request.forEach { (k, v) -> put(k, v) }
                }
                val out = process?.outputStream
                    ?: throw DshBridgeException("dsh 进程已退出")
                try {
                    out.write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                } catch (e: Exception) {
                    throw DshBridgeException("写请求失败（进程可能已退出）: " + (e.message ?: ""))
                }
                val reply = readReply(id, timeoutMs)
                if (reply["ok"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() != true) {
                    throw DshBridgeException(reply["error"]?.jsonPrimitive?.contentOrNull ?: "插件返回失败")
                }
                // ⚠️ 返回 result 的**原值**，不要在这里强转 jsonObject。
                //
                // dsh 工具普遍 return JSON.stringify({...}) —— 也就是 result 是一个
                // **字符串**，不是对象。强转 jsonObject 会失败并静默变成空对象，
                // 于是每个工具都返回 "{}"（真机实测：engagement_open 明明写进了库，
                // 返回给模型的是空对象）。类型判断留给调用方。
                return reply["result"]
            }
        }
    
        /**
         * 读到 id 匹配的那一行为止。
         *
         * 垫片是串行的，所以正常情况下下一行就是。但启动期的 ready 行（id=0）可能还在缓冲里，
         * 这里丢掉不匹配的行比「读一次就假设它是答案」稳 —— 后者在真机上偶发把
         * ready 行当成某个工具的结果。
         */
        private fun readReply(id: Long, timeoutMs: Long): JsonObject {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val line = readLineWithTimeout(deadline - System.currentTimeMillis()) ?: break
                val obj = runCatching { McpJson.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                // 垫片可能在这中间**反向请求宿主**（terminals / fs / subagents）。
                // 这类行的 id 是 "h1" 这种字符串，不是我们要的数字，但必须立刻处理 ——
                // 否则垫片在那边死等答复，我们在这边死等它的答复，直接互锁。
                if (obj["call"]?.jsonPrimitive?.contentOrNull == "__host") {
                    serveHostCall(obj)
                    continue
                }
                val got = obj["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: continue
                if (got == id) return obj
            }
            throw DshBridgeException("等插件答复超时（" + (timeoutMs / 1000) + " 秒）")
        }

        /**
         * 处理一次垫片发来的反向调用，并把结果写回它的 stdin。
         *
         * 注意：这个写是**对同一管道的另一次写**，与外层的 call() 共用 outputStream ——
         * 所以整段必须在 lock 内（call() 已经持锁，readReply 在锁内被调，天然满足）。
         */
        private fun serveHostCall(obj: JsonObject) {
            val reqId = obj["id"]?.jsonPrimitive?.contentOrNull ?: return
            val method = obj["method"]?.jsonPrimitive?.contentOrNull ?: ""
            val args = runCatching { obj["args"]?.jsonObject }.getOrNull() ?: JsonObject(emptyMap())
            val reply = try {
                val handler = hostHandler
                    ?: throw DshBridgeException("本机没有接线服务实现（hostHandler 为空）")
                val value = handler(method, args)
                buildJsonObject {
                    put("id", reqId)
                    put("call", "__hostReply")
                    put("ok", true)
                    put("result", value ?: kotlinx.serialization.json.JsonNull)
                }
            } catch (e: Throwable) {
                buildJsonObject {
                    put("id", reqId)
                    put("call", "__hostReply")
                    put("ok", false)
                    put("error", (e.message ?: e.javaClass.simpleName).take(300))
                }
            }
            runCatching {
                process?.outputStream?.let { out ->
                    out.write((reply.toString() + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }.onFailure { e ->
                LogStore.w("DSH", "回写宿主服务答复失败（" + method + "）: " + (e.message ?: ""))
            }
        }
    
        /**
         * 带超时读一行。
         *
         * 用「后台线程塞进队列 + 主线程带超时取」而不是 `ready()` ——
         * BufferedReader 没有可中断的读，超时后线程会一直挂在管道上。
         * 这里让它挂着：超时只是放弃**这一次**等待，进程本来就要被 kill。
         */
        private fun readLineWithTimeout(timeoutMs: Long): String? {
            if (timeoutMs <= 0) return null
            val r = reader ?: return null
            val box = arrayOfNulls<String>(1)
            val latch = CountDownLatch(1)
            Thread({
                runCatching { box[0] = r.readLine() }
                latch.countDown()
            }, "dsh-read-" + pluginId).apply { isDaemon = true }.start()
            return if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)) box[0] else null
        }
    
        /** 停掉进程。幂等。 */
        fun stop() {
            synchronized(lock) {
                runCatching {
                    process?.outputStream?.write("{\"id\":0,\"call\":\"dispose\"}\n".toByteArray())
                    process?.outputStream?.flush()
                }
                runCatching { process?.waitFor(2, TimeUnit.SECONDS) }
                runCatching { process?.destroyForcibly() }
                runCatching { reader?.close() }
                process = null
                reader = null
            }
        }
    }
    