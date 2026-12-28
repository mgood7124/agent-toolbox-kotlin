package com.mcp.composition.plugin
    
    import android.content.Context
    import com.mcp.FileTarget
    import com.mcp.FsProvider
    import com.mcp.LogStore
    import com.mcp.ProotEnvironment
    import java.io.File
    import kotlinx.serialization.json.JsonObject
    import kotlinx.serialization.json.buildJsonObject
    import kotlinx.serialization.json.jsonPrimitive
    import kotlinx.serialization.json.contentOrNull
    import kotlinx.serialization.json.put
    
    /** 把 FsProvider 的一次路径解析翻译成一次无状态脚本 RPC。 */
    class PluginFsProvider(
        private val pluginId: String,
        private val pluginRoot: File,
        private val impl: PluginImpl.Script,
        runBash: (String, Long) -> String,
    ) : FsProvider {
        override val id: String = "plugin:" + pluginId
        private val bridge = PluginRpcBridge(pluginRoot, impl, runBash)
    
        override fun resolveTarget(ctx: Context, path: String): Pair<FileTarget, String?> {
            return try {
                val result = bridge.call(buildJsonObject {
                    put("call", "resolveTarget")
                    put("path", path)
                    put("cwd", ctx.filesDir.absolutePath)
                })
                mapResult(path, result)
            } catch (e: Exception) {
                val reason = e.message ?: e.javaClass.simpleName
                LogStore.w("PLUGIN", "插件文件系统调用失败: " + pluginId + ": " + reason)
                // fail closed：绝不回落 LocalFsProvider，否则用户以为走了插件，实际却访问了本地路径。
                FileTarget.None(File(path)) to ("插件文件系统暂不可用: " + reason)
            }
        }
    
        companion object {
            /** 纯 JSON 映射独立出来，Android Context 不进入协议测试。 */
            fun mapResult(requestedPath: String, result: JsonObject): Pair<FileTarget, String?> {
                result["deny"]?.jsonPrimitive?.contentOrNull?.let {
                    return FileTarget.None(File(requestedPath)) to it
                }
                if (result["none"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true) {
                    return FileTarget.None(File(requestedPath)) to null
                }
                val path = result["path"]?.jsonPrimitive?.contentOrNull
                if (!path.isNullOrBlank()) return FileTarget.FileRef(File(path)) to null
                return FileTarget.None(File(requestedPath)) to "插件文件系统暂不可用: result 必须包含 path、deny 或 none"
            }
        }
    }
    
    /** 声明级依赖检查：只查文件，不执行脚本，可在主线程扫描时调用。 */
    internal object PluginProvidesDependencies {
        fun missing(context: Context, root: File, provides: List<PluginProvideSpec>): List<String> {
            val missing = linkedSetOf<String>()
            for (spec in provides) {
                val script = spec.scriptImpl() ?: continue
                if (PluginExecutor.readEntry(root, script.entry) == null) {
                    missing.add("脚本不存在或路径越界: " + script.entry)
                }
                if (!interpreterAvailable(context, script.interpreter)) {
                    missing.add("解释器不可用: " + script.interpreter)
                }
            }
            return missing.toList()
        }

        /**
         * 解释器是否可用 —— 用**列目录**判断，不要用 `File.isFile`。
         *
         * ## 为什么不用 isFile（真机踩到的坑）
         *
         * PRoot rootfs 里有一批文件（python3.13 / node / perl …）是 root:root 且 SELinux 类别为
         * `u:object_r:app_data_file:s0`（**没有** MLS 的 c233,c257,c512,c768 后缀），
         * 而 App 进程自己的类别是带后缀的那一套。App 直接 `stat` 这类文件会被 SELinux 挡，
         * `File.isFile` 恒为 false —— 但 PRoot 启动后 guest 里以 root 运行，`python3` 完全可用。
         *
         * 结果就是「技能里的 python 脚本跑得好好的，插件里的 python 脚本却永远停在 PENDING」。
         *
         * ## 为什么列目录可以
         *
         * 父目录 `usr/bin` 属于 app 自己（10489），列出条目只需目录的读权限，
         * 不触碰目标文件自身的类别判定。代价是只验证「名字在」，不验证可执行。
         * 这已经够用：解释器是随 rootfs 一起解包的固定内容，不存在「文件在但坏了」的正常情形；
         * 真跑失败会落到 RPC 的错误通道上，同样看得见原因。
         */
        private fun interpreterAvailable(context: Context, interpreter: String): Boolean {
            val candidates = when (interpreter) {
                "python", "python3" -> listOf("python3")
                "node" -> listOf("node")
                "sh" -> listOf("sh")
                else -> listOf("bash")
            }
            val binDir = File(ProotEnvironment.rootfsDir(context), "usr/bin")
            val present = runCatching { binDir.list()?.toSet() ?: emptySet() }.getOrDefault(emptySet())
            if (present.isEmpty()) {
                // 目录都列不出来：rootfs 还没解包好，按「不可用」报，让插件停在 PENDING 而不是 FAILED。
                return false
            }
            return candidates.any { it in present }
        }
    }
    