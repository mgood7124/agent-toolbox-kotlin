package com.mcp.composition.plugin
    
    import android.content.Context
    import com.mcp.LogStore
    import com.mcp.ShellProvider
    import com.mcp.ShellResult
    import java.io.File
    import kotlinx.serialization.json.JsonObject
    import kotlinx.serialization.json.buildJsonObject
    import kotlinx.serialization.json.contentOrNull
    import kotlinx.serialization.json.intOrNull
    import kotlinx.serialization.json.jsonPrimitive
    import kotlinx.serialization.json.put
    
    /**
     * 把 [ShellProvider] 的一次执行翻译成一次无状态脚本 RPC。
     *
     * ## 为什么这个键比 fs 危险得多
     *
     * fs 决定「文件读写走哪」，shell 决定「命令在哪执行」。后者一旦被插件接管，
     * 所有 run_bash / PTC 程序里的 bash 调用都会落到插件脚本指定的地方 ——
     * 包括用户以为在设备上跑的那些。因此它在白名单里带 `requiresGrant`：
     * 装上插件不等于允许接管，用户必须在启用弹窗里**显式点过同意**。
     *
     * ## 协议（与 fs 的 PluginFsProvider 同形，不另造一套）
     *
     * 请求（stdin 一行 JSON）：
     * ```
     * {"call":"execute","script":"<要执行的脚本>","timeoutSeconds":300,"cwd":"<filesDir>"}
     * ```
     *
     * 答复（stdout 一行 JSON）：
     * ```
     * {"ok":true,"result":{"exitCode":0,"output":"...","timedOut":false,"truncated":false}}
     * {"ok":false,"error":"为什么跑不了"}
     * ```
     *
     * `exitCode` 缺失按 -1 处理（"命令根本没跑起来"），不是 0 —— 把失败说成成功，
     * 模型会基于一个假的成功继续往下做。
     *
     * ## 失败必须关死
     *
     * RPC 抛错时返回一条 `exitCode = -1` 的结果并带上原因，**绝不回落到 PRoot**。
     * 回落等于「用户以为命令跑在插件给的沙箱里，实际跑在本机」，这比直接报错危险得多。
     */
    class PluginShellProvider(
        private val pluginId: String,
        private val pluginRoot: File,
        private val impl: PluginImpl.Script,
        runBash: (String, Long) -> String,
    ) : ShellProvider {
    
        override val id: String = "plugin:" + pluginId
    
        /** 最近一次失败原因；没有失败过为 null。UI 的 proot_status 会展示它。 */
        @Volatile
        override var lastError: String? = null
            private set
    
        private val bridge = PluginRpcBridge(pluginRoot, impl, runBash)
    
        /**
         * 就绪判定：脚本文件存在即视为就绪。
         *
         * 不在这里跑一次试探调用 —— 那会把「插件给了个会超时的后端」变成启动阻塞。
         * 真正的失败会在第一次 `execute` 时暴露，并且那时候有具体脚本可以归因。
         */
        override fun isReady(ctx: Context): Boolean =
            PluginExecutor.readEntry(pluginRoot, impl.entry) != null
    
        /** 与 [isReady] 同源：能否跑取决于脚本在不在，没有额外的初始化步骤。 */
        override suspend fun ensureInitialized(ctx: Context, onProgress: (String) -> Unit): Boolean {
            val ready = isReady(ctx)
            if (!ready) lastError = "插件脚本不存在或路径越界: " + impl.entry
            return ready
        }
    
        override fun execute(
            ctx: Context,
            script: String,
            timeoutSeconds: Long,
            onLine: ((String) -> Unit)?,
        ): ShellResult {
            val request = buildJsonObject {
                put("call", "execute")
                put("script", script)
                put("timeoutSeconds", timeoutSeconds)
                put("cwd", ctx.filesDir.absolutePath)
            }
            return try {
                val result = bridge.call(request)
                val mapped = mapResult(result)
                lastError = if (mapped.exitCode == 0) null else "插件命令返回非零退出码: " + mapped.exitCode
                // onLine 是流式回调，而 RPC 是「一次拿完」的：整段输出按行补发一次。
                // 不发的后果是 run_bash 的实时日志在插件后端下永远是空的（用户以为卡住）。
                if (onLine != null && mapped.output.isNotEmpty()) {
                    mapped.output.lineSequence().forEach { runCatching { onLine(it) } }
                }
                mapped
            } catch (e: Exception) {
                val reason = e.message ?: e.javaClass.simpleName
                lastError = reason
                LogStore.w("PLUGIN", "插件命令执行失败: " + pluginId + ": " + reason)
                ShellResult(
                    exitCode = -1,
                    output = "插件命令执行失败（未回落到本机 shell）: " + reason,
                )
            }
        }
    
        override fun status(ctx: Context): String {
            val ready = isReady(ctx)
            val base = "插件命令后端 " + pluginId + "（" + impl.interpreter + "）· " +
                (if (ready) "脚本就绪" else "脚本缺失")
            return lastError?.let { base + "　最近错误：" + it } ?: base
        }
    
        companion object {
            /**
             * JSON → [ShellResult]。独立成函数是为了让协议测试不需要 Android Context。
             */
            fun mapResult(result: JsonObject): ShellResult = ShellResult(
                // 缺 exitCode 按 -1，不按 0：把「没有答复」当成成功会让模型继续做错事。
                exitCode = result["exitCode"]?.jsonPrimitive?.intOrNull ?: -1,
                output = result["output"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                timedOut = result["timedOut"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false,
                truncated = result["truncated"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false,
            )
        }
    }
    