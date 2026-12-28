package com.mcp.composition.plugin
    
    import android.content.Context
    import com.mcp.LogStore
    import com.mcp.SubprocessProvider
    import java.io.File
    import java.io.InputStream
    import java.io.OutputStream
    import java.util.concurrent.TimeUnit
    import java.util.concurrent.atomic.AtomicBoolean
    import kotlinx.serialization.json.JsonObject
    import kotlinx.serialization.json.buildJsonObject
    import kotlinx.serialization.json.contentOrNull
    import kotlinx.serialization.json.intOrNull
    import kotlinx.serialization.json.jsonPrimitive
    import kotlinx.serialization.json.put
    
    /**
     * 把 [SubprocessProvider] 的「启动一个常驻进程」翻译成一次插件脚本 RPC。
     *
     * ## 与 shell / fs 的关键差别：这里**没有**可以交还给宿主的 Process
     *
     * 另两个接缝的返回是纯数据（FileTarget / ShellResult），一次 RPC 拿回来就完事。
     * 而 `SubprocessProvider.start()` 必须返回一个**活着的 `java.lang.Process`** ——
     * 调用方（BashTaskManager / AsyncTaskTools / BuildTools）会拿着它
     * `waitFor()` / `exitValue()` / `destroyForcibly()` / 读它的 stdin、stdout。
     *
     * 插件脚本做不到「把本机的一个真实进程句柄交出来」。所以这里返回的是一只**代理 Process**：
     *
     *   start() → RPC 让插件**启动**它自己的东西（可能是远程容器、一个服务端点……）
     *           → 插件回一个 handle_id
     *           → 宿主拿到 PluginProcess(handle_id)，之后的每个 Process 方法都翻成一次 RPC：
     *             waitFor / exitValue / destroy → {"call":"wait", "handle":...} 等
     *
     * ## 这只代理 Process 的诚实边界（读代码的人必须知道）
     *
     *  - `getInputStream()` 返回的流**读的是插件给出的输出文本**，不是远端真正的字节流；
     *    真正的实时输出由插件自己决定推到哪（通常是它自己的日志文件）。
     *  - `getOutputStream()` 接到的字节会在 `close()` 时作为 `stdin` 一并交给插件。
     *  - `exitValue()` 在还没结束时抛 `IllegalThreadStateException`（与真实 Process 契约一致）；
     *    插件没给 exitCode 时按 -1 —— 与 shell 那边同一条理由：把「没有答复」当成成功
     *    会让上层继续做错事。
     *
     * ## 失败必须关死
     *
     * RPC 抛错 → start() 直接抛异常。调用方已经按「启动失败」写了分支（BashTaskManager 会
     * 把任务置 FAILED 并记日志），**绝不虚构一个 Process 让它以为在跑**。
     */
    class PluginProcess(
        private val handleId: String,
        private val bridge: PluginRpcBridge,
        private val pluginId: String,
    ) : Process() {
    
        private val destroyed = AtomicBoolean(false)
        private val stdinBuffer = java.io.ByteArrayOutputStream()
    
        @Volatile
        private var cachedExit: Int? = null
    
        override fun getOutputStream(): OutputStream = object : OutputStream() {
            override fun write(b: Int) {
                stdinBuffer.write(b)
            }
    
            override fun write(b: ByteArray, off: Int, len: Int) {
                stdinBuffer.write(b, off, len)
            }
    
            /**
             * 真实 Process 的 stdin close 意味着「输入结束，可以开始干了」。
             * 这里借这个时机把攒下的 stdin 一次性交给插件 —— 早交会让插件拿到半截输入。
             */
            override fun close() {
                if (stdinBuffer.size() == 0) return
                runCatching {
                    bridge.call(
                        buildJsonObject {
                            put("call", "stdin")
                            put("handle", handleId)
                            put("data", stdinBuffer.toString("UTF-8"))
                        },
                    )
                }.onFailure { LogStore.w("PLUGIN", "插件进程 stdin 投递失败: " + pluginId + ": " + it.message) }
            }
        }
    
        /**
         * 输出流内容**不是**远端过程的字节流。
         *
         * 每次读都问插件「现在有什么输出」，把返回的 output 整段当字节给出去。
         * 这不是流式语义（读两次会拿到同一段），但足以让「读日志判断进度」的上层工作，
         * 而且不会伪造「已经结束」这个事实。需要实时字节流的场景只能由插件自己落文件。
         */
        override fun getInputStream(): InputStream {
            val text = runCatching {
                bridge.call(buildJsonObject { put("call", "output"); put("handle", handleId) })
            }.getOrNull()?.get("output")?.jsonPrimitive?.contentOrNull.orEmpty()
            return java.io.ByteArrayInputStream(text.toByteArray(Charsets.UTF_8))
        }
    
        override fun getErrorStream(): InputStream = java.io.ByteArrayInputStream(ByteArray(0))
    
        /** 无参版本：一直等到插件报结束，再取退出码（与 java.lang.Process 的契约一致）。 */
    override fun waitFor(): Int {
        waitFor(-1L, TimeUnit.MILLISECONDS)
        return exitValue()
    }
    
        /**
         * 等插件报结束。`timeoutMs < 0` 表示一直等（与 Process 契约一致）。
         *
         * 实现是**轮询**而不是阻塞回调：RPC 是同步的一次脚本调用，没有推送通道。
         * 轮询间隔从 200ms 起、每次乘 1.5 封顶 2s —— 后台任务通常跑几分钟，
         * 固定 200ms 会把脚本通道打满（每次都是一次解释器启动）。
         */
        override fun waitFor(timeoutMs: Long, unit: TimeUnit): Boolean {
            val deadline = if (timeoutMs < 0) Long.MAX_VALUE else System.currentTimeMillis() + unit.toMillis(timeoutMs)
            var interval = 200L
            while (System.currentTimeMillis() < deadline) {
                val reply = runCatching {
                    bridge.call(buildJsonObject { put("call", "wait"); put("handle", handleId) })
                }.getOrNull() ?: return false
                val done = reply["done"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
                if (done) {
                    cachedExit = reply["exitCode"]?.jsonPrimitive?.intOrNull ?: -1
                    return true
                }
                if (destroyed.get()) return true
                val sleep = minOf(interval, maxOf(0L, deadline - System.currentTimeMillis()))
                if (sleep > 0) runCatching { Thread.sleep(sleep) }
                interval = (interval * 3 / 2).coerceAtMost(2000L)
            }
            return false
        }
    
        /** 还没结束就抛 —— 与真实 Process 的契约一致（调用方据此区分「跑完了」与「还在跑」）。 */
        override fun exitValue(): Int {
            cachedExit?.let { return it }
            val reply = runCatching {
                bridge.call(buildJsonObject { put("call", "wait"); put("handle", handleId) })
            }.getOrNull()
            val done = reply?.get("done")?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
            if (!done) throw IllegalThreadStateException("插件进程仍在运行: " + handleId)
            val code = reply?.get("exitCode")?.jsonPrimitive?.intOrNull ?: -1
            cachedExit = code
            return code
        }
    
        override fun destroy() {
            if (!destroyed.compareAndSet(false, true)) return
            runCatching {
                bridge.call(buildJsonObject { put("call", "kill"); put("handle", handleId) })
            }.onFailure { LogStore.w("PLUGIN", "插件进程终止失败: " + pluginId + ": " + it.message) }
        }
    
        override fun isAlive(): Boolean = !destroyed.get() && cachedExit == null
    }
    
    /**
     * 把 [SubprocessProvider] 接到插件脚本上。
     *
     * 能力键 `subprocess`，与 shell 一样需要用户逐插件授权：它启动的是**常驻**进程，
     * 比一次性命令更容易被用来长期占用资源或建立外连通道。
     *
     * RPC 契约（与 fs / shell 同形，一次调用一次脚本，请求 stdin / 答复 stdout）：
     *
     * ```text
     * {"call":"start","script":"<要跑的脚本>","log":"<宿主给的日志路径>","cwd":"<filesDir>"}
     * → {"ok":true,"result":{"handle":"h-1"}}
     *
     * {"call":"wait","handle":"h-1"}   → {"ok":true,"result":{"done":false}}
     *                                  → {"ok":true,"result":{"done":true,"exitCode":0}}
     * {"call":"output","handle":"h-1"} → {"ok":true,"result":{"output":"..."}}
     * {"call":"stdin","handle":"h-1","data":"..."}  → {"ok":true,"result":{}}
     * {"call":"kill","handle":"h-1"}   → {"ok":true,"result":{}}
     * ```
     *
     * `handle` 由插件自己定义（可能是它内部的作业 id，也可能是远端容器名）。
     * 宿主只负责原样带回来 —— 这样插件可以用任意方式实现「后台进程」。
     */
    class PluginSubprocessProvider(
        private val pluginId: String,
        private val pluginRoot: File,
        private val impl: PluginImpl.Script,
        runBash: (String, Long) -> String,
    ) : SubprocessProvider {
    
        override val id: String = "plugin:" + pluginId
    
        private val bridge = PluginRpcBridge(pluginRoot, impl, runBash)
    
        override fun start(ctx: Context, script: String, logFile: File): Process {
            val reply = try {
                bridge.call(
                    buildJsonObject {
                        put("call", "start")
                        put("script", script)
                        put("log", logFile.absolutePath)
                        put("cwd", ctx.filesDir.absolutePath)
                    },
                )
            } catch (e: Exception) {
                // 不虚构 Process：调用方已经按「启动失败」处理，编一个假的只会让它以为在跑。
                val reason = e.message ?: e.javaClass.simpleName
                LogStore.w("PLUGIN", "插件进程启动失败: " + pluginId + ": " + reason)
                throw IllegalStateException("插件进程启动失败（未回落到本机进程）: " + reason, e)
            }
            val handle = reply["handle"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalStateException("插件进程启动失败：答复缺少 handle")
            return PluginProcess(handle, bridge, pluginId)
        }
    }
    