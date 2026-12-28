package com.mcp.composition.plugin
    
    import com.mcp.serialization.McpJson
    import java.io.File
    import kotlinx.serialization.json.JsonObject
    import kotlinx.serialization.json.jsonObject
    import kotlinx.serialization.json.jsonPrimitive
    import kotlinx.serialization.json.contentOrNull
    
    /** provides 脚本 RPC 的固定失败；调用方必须把原因展示给工具调用者。 */
    class PluginRpcException(message: String) : Exception(message)
    
    /**
     * 插件能力 RPC：每次调用独立执行一次脚本，请求走 stdin，答复取 stdout。
     * 不保留解释器进程，避免一个文件调用留下的全局状态污染下一次调用。
     */
    class PluginRpcBridge(
        private val pluginRoot: File,
        private val impl: PluginImpl.Script,
        private val runBash: (String, Long) -> String,
    ) {
        fun call(request: JsonObject): JsonObject {
            val script = PluginExecutor.entryFile(pluginRoot, impl.entry)
                ?: throw PluginRpcException("脚本不存在或路径越界: " + impl.entry)
            // 按路径执行（不是 -c 传内容）：脚本里的 __file__ 才成立。
            // stdin 整个留给请求 JSON（构造说明见 buildPayloadInvocation）。
            // 会话身份同样挂环境变量：provides 脚本也是「替某个会话干活」，按会话隔离的状态不能丢。
            val invocation = PluginExecutor.withSessionEnv(
                PluginExecutor.buildPayloadInvocation(
                    impl.interpreter, script.absolutePath, request.toString(),
                    cwd = pluginRoot.absolutePath,
                ),
            )
            val raw = runBash(invocation, impl.timeoutSeconds)
            val reply = try {
                McpJson.parseToJsonElement(raw.trim()).jsonObject
            } catch (e: Exception) {
                throw PluginRpcException("脚本未返回合法 JSON: " + raw.take(300))
            }
            val ok = reply["ok"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
                ?: throw PluginRpcException("脚本答复缺少布尔字段 ok")
            if (!ok) {
                throw PluginRpcException(reply["error"]?.jsonPrimitive?.contentOrNull ?: "脚本返回失败")
            }
            return reply["result"] as? JsonObject
                ?: throw PluginRpcException("脚本答复缺少对象字段 result")
        }
    }
    