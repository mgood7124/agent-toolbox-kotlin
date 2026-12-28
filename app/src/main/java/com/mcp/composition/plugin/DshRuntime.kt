package com.mcp.composition.plugin

import android.content.Context
import com.mcp.LogStore
import com.mcp.toolbox.ToolDef
import java.io.File
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/**
 * 进程内所有 dsh 插件桥的登记处 + 垫片脚本的解包点。
 *
 * ## 为什么要有这一层（而不是让 PluginManager 自己 new 桥）
 *
 * 1. **垫片脚本只有一份**：assets 里的 `dsh/dsh_host.mjs` 每次启用插件都解包一遍是浪费，
 *    更要紧的是「解包到哪」必须唯一 —— 落到每个插件目录里会出现 N 份副本，改一处不生效。
 * 2. **桥必须按插件复用**：dsh 工具是有状态的（terminal_open 开会话、terminal_send 再用）。
 *    每次重扫插件都 new 一个桥 = 把用户正在用的终端会话全丢掉。
 *    这里按插件 id 缓存，重扫时复用、插件禁用时才 [release]。
 * 3. **撤销要能收干净**：插件账本回放时只调一个 [release]，不用关心进程/线程细节。
 *
 * ## 与 [PluginRegistry] 账本的关系
 *
 * 本对象**不记账**：谁启用谁负责在撤销动作里调 [release]。
 * 这样做是因为桥的生命周期比单个工具长（一个插件可能注册 6 个工具、共用一条进程），
 * 让每个工具各自持一个撤销动作反而会把进程提前杀掉。
 */
object DshRuntime {

    private const val TAG = "DSH"

    /** 垫片脚本落地位置（相对 filesDir）。 */
    private const val SHIM_DIR = "dsh-runtime"
    private const val SHIM_NAME = "dsh_host.mjs"

    private val bridges = ConcurrentHashMap<String, CachedBridge>()

    /**
     * 插件通过代码注册的**非工具贡献**：提示词段、上下文、事件绑定。
     *
     * 为什么单独收一份：这些能力没有「工具」这个壳，以前只存在桥对象里，
     * 桥被缓存后就没人再取 —— 插件写了提示词段，宿主根本不知道。
     * 键与 [bridges] 一致（pluginId#入口链），插件卸载时一并清掉。
     */
    private val contributions = ConcurrentHashMap<String, Contribution>()

    /** 一份入口链的非工具贡献。 */
    data class Contribution(
        val toolCount: Int,
        val sections: List<DshPluginBridge.PromptSection>,
        val contexts: List<DshPluginBridge.PromptSection>,
        val events: List<DshPluginBridge.EventBinding>,
        val hookErrors: List<String>,
    )

    /**
     * 把宿主侧发生的事件推给**所有**已加载的 dsh 插件。
     *
     * 用于 subagent/start、subagent/end 这类「宿主才知道何时发生」的事件：
     * 插件订了它，就该真的收到；收不到至少也要在 events[].wired 里说实话。
     *
     * 广播语义：不按插件过滤（插件自己按 payload 里的 session 判断与它有没有关系），
     * 与 dsh 的 scope 过滤相比是粗的，但**比不触发好**，而且不会误报「已接通」。
     */
    fun emitHostEvent(event: String, payload: kotlinx.serialization.json.JsonObject) {
        for ((_, cached) in bridges) {
            runCatching { cached.bridge.emitEvent(event, payload) }
        }
    }

    /** 取某个插件的全部非工具贡献（没有就返回空表，不抛）。 */
    fun contributionsOf(pluginId: String): List<Contribution> =
        contributions.entries.filter { it.key.startsWith(pluginId + "#") }.map { it.value }

    /** 该插件注册的全部提示词段，已按 order / name 排序（顺序稳定才不会破坏前缀缓存）。 */
    fun promptSectionsOf(pluginId: String): List<DshPluginBridge.PromptSection> =
        contributionsOf(pluginId)
            .flatMap { it.sections }
            .distinctBy { it.name }
            .sortedWith(compareBy({ it.order }, { it.name }))

    /** 该插件注册的事件绑定。 */
    fun eventsOf(pluginId: String): List<DshPluginBridge.EventBinding> =
        contributionsOf(pluginId).flatMap { it.events }.distinctBy { it.name }

    /** 插件卸载时清掉贡献（与桥一起撤）。 */
    fun forgetContributions(pluginId: String) {
        contributions.keys.filter { it.startsWith(pluginId + "#") }.forEach { contributions.remove(it) }
    }

    @Volatile
    private var shimFile: File? = null

    /**
     * 把 assets 里的垫片解包到 filesDir，返回路径。**幂等**，多次调用只解包一次。
     *
     * 每次都重写（而不是「存在就跳过」）是有意的：App 升级后垫片可能变了，
     * 而升级不会自动清理 filesDir。文件很小（几 KB），重写的代价可以忽略，
     * 换来的是「升级后行为一定与 APK 里的一致」。
     */
    fun ensureShim(context: Context): File? {
        shimFile?.takeIf { it.isFile }?.let { return it }
        return try {
            val dir = File(context.filesDir, SHIM_DIR)
            if (!dir.isDirectory && !dir.mkdirs()) {
                LogStore.w(TAG, "建不了垫片目录: " + dir.absolutePath)
                return null
            }
            val target = File(dir, SHIM_NAME)
            context.assets.open("dsh/" + SHIM_NAME).use { input ->
                target.outputStream().use { out -> input.copyTo(out) }
            }
            shimFile = target
            target
        } catch (e: Exception) {
            LogStore.w(TAG, "解包 dsh 垫片失败: " + (e.message ?: ""))
            null
        }
    }

    /** 判断一个插件目录是不是**可加载的 dsh 包**（而不是只有能力声明的普通插件）。 */
    fun isDshModule(root: File): Boolean =
        File(root, "lib/index.js").isFile && File(root, "package.json").isFile

    /** 额外的入口清单文件名（放在插件根）。缺省只加载 lib/index.js。 */
    private const val ENTRIES_FILE = "dsh-entries.json"

    /**
     * 这个 dsh 包要加载哪些入口。
     *
     * 一个 npm 包可以同时导出**多个可独立挂载的 Cordis 插件** ——
     * dsh-purge 就是 `.` = lib/index.js（宿主侧清洗）+ `./redteam/tools` =
     * 66 个红队工具。只认 lib/index.js 会把后者整个漏掉，而它才是真正有用的那半。
     *
     * 入口清单放在插件根（而不是写死在 App 里）：新包接进来不该需要改 APK。
     * 清单只用来**追加**，主入口永远加载。
     */
    fun entriesOf(root: File): List<List<String>> {
        val custom = runCatching {
            val file = File(root, ENTRIES_FILE)
            if (!file.isFile) return@runCatching emptyList<List<String>>()
            val el = kotlinx.serialization.json.Json.parseToJsonElement(file.readText())
            val arr = el as? kotlinx.serialization.json.JsonArray ?: return@runCatching emptyList()
            arr.mapNotNull { item ->
                // 一个元素可以是**一条链**（数组）或单个入口（字符串）。
                // 链内的入口按顺序 apply、**共用同一个 ctx** —— 这是 dsh 的服务模型：
                // redteam store 发布 ctx.redteam，redteam tools 再读它。
                // 分成两个进程的话工具永远拿不到 store（症状是「落库工具全都 undefined」）。
                val raw = when (item) {
                    is kotlinx.serialization.json.JsonArray ->
                        item.mapNotNull { it.jsonPrimitive.contentOrNull }
                    else -> listOfNotNull(item.jsonPrimitive.contentOrNull)
                }
                raw.map { it.trim() }.filter { it.isNotBlank() && !it.contains("..") }.takeIf { it.isNotEmpty() }
            }
        }.getOrElse { emptyList() }
        // 主入口单独一条链：它加载失败不影响别的链。
        return (listOf(listOf("lib/index.js")) + custom)
            .distinct()
            .filter { chain -> chain.all { it.isNotBlank() } }
    }

    /**
     * 取（或建）某个插件的桥，并拉一次工具清单转成 [ToolDef]。
     *
     * 失败一律返回空清单 + 记日志：一个 dsh 包加载不了，不能连累同目录下
     * 手写的能力声明工具（那部分是完全独立的加载路径）。
     *
     * @param sessionProvider 当前执行所属会话 id（dsh 工具有按会话隔离的状态）
     */
    fun toolsFor(
        context: Context,
        pluginId: String,
        root: File,
        sessionProvider: () -> String?,
        onError: ((String) -> Unit)? = null,
    ): List<ToolDef> {
        val shim = ensureShim(context) ?: run {
            onError?.invoke("解包 dsh 垫片失败（检查 assets/dsh/dsh_host.mjs）")
            return emptyList()
        }
        val out = mutableListOf<ToolDef>()
        for (chain in entriesOf(root)) {
            // 一条链 = 一个进程。**每条链单独 try**：一条加载失败不能连累别的链
            // （dsh-purge 的 lib/index.js 依赖桌面宿主、注定不完整，
            //   而 store+tools 这条链是完全可用的 66 个工具）。
            out.addAll(oneChain(context, pluginId, root, chain, shim, sessionProvider, onError))
        }
        return out
    }

    /** 加载一条入口链。失败返回空清单，绝不抛。 */
    private fun oneChain(
        context: Context,
        pluginId: String,
        root: File,
        chain: List<String>,
        shim: File,
        sessionProvider: () -> String?,
        onError: ((String) -> Unit)? = null,
    ): List<ToolDef> {
        val entry = chain.joinToString(",")
        // 缓存键要带整条链：同一组入口共用一个进程，链变了就是另一条。
        val key = pluginId + "#" + entry
        return try {
            // 目录内容变了要重建桥：dsh 只在 import 时读代码，改了文件不重建就永远跑旧的。
            val fingerprint = fingerprintOf(root)
            val cached = bridges[key]
            val bridge = if (cached != null && cached.fingerprint == fingerprint) {
                cached.bridge
            } else {
                cached?.bridge?.stop()
                DshPluginBridge(
                    pluginId = pluginId,
                    moduleDir = root,
                    entry = entry,
                    hostScript = shim,
                    launcher = { script, module, ent ->
                        startInProot(context, script, module, ent, dataRootFor(context, pluginId, root))
                    },
                ).also { b ->
                    // 反向调用接线：垫片要 terminals / fs / subagents 时走宿主实现
                    // （终端要起 PRoot 进程、fs 要读本机文件、subagents 要知道谁在跑，
                    //   这三件事只有宿主能做）。
                    b.hostHandler = DshHostServices.handlerFor(context, pluginId)
                    bridges[key] = CachedBridge(b, fingerprint)
                }
            }
            bridge.start()
            val specs = bridge.listTools()
            if (specs.isEmpty()) {
                // **必须记进注册表**，不能只打日志。
                // 只打日志的后果是用户看到的就是「插件已启用、注册工具数 0」，
                // 既没有原因也没有下一步 —— 这次排查就卡在这里。
                val why = bridge.applyError ?: "入口没有注册任何工具"
                LogStore.w(TAG, "dsh 入口 " + entry + " 没交回工具: " + why)
                onError?.invoke("dsh 入口 " + entry + " 未交回工具: " + why)
                return emptyList()
            }
            LogStore.i(
                TAG,
                "dsh 入口 " + entry + " 提供 " + specs.size + " 个工具，依赖服务: " + bridge.services,
            )
            // 把插件声明的提示词段 / 上下文 / 事件**登记到进程级**：
            // 这些不属于工具，但同样要进提示词与诊断 —— 以前只存在桥对象里，没人取，等于丢了。
            contributions[pluginId + "#" + entry] = Contribution(
                toolCount = specs.size,
                sections = bridge.promptSections,
                contexts = bridge.promptContexts,
                events = bridge.events,
                hookErrors = bridge.hookErrors,
            )
            DshToolFactory.build(pluginId, bridge, sessionProvider, specs)
        } catch (e: Exception) {
            val msg = "加载 dsh 入口 " + entry + " 失败: " + (e.message ?: e.javaClass.simpleName)
            LogStore.w(TAG, msg)
            onError?.invoke(msg)
            emptyList()
        }
    }

    /**
     * 在 PRoot 里起一个**长活** node 进程，stdin/stdout 直通给桥。
     *
     * 为什么不能像别的工具那样「把脚本写进 stdin 再等它跑完」：
     * 桥要的是一个**双向还活着**的进程 —— 每次 invoke 都往它的 stdin 写一行、
     * 再从 stdout 读一行。所以这里只借 PRoot 的进程构造，不碰它的输出收集
     * （ProotEnvironment.execute 会接管 stdout，那样桥就收不到答复了）。
     *
     * 用 `exec` 让 node 顶替 shell 进程：否则杀进程时杀的是外层 bash，
     * node 会变成孤儿一直挂着，插件「停止」看起来生效了却还在占内存。
     */
    private fun startInProot(
        context: Context,
        script: File,
        module: File,
        entry: String,
        dataRoot: File,
    ): Process {
        // PRoot 与 Android 共用同一个文件系统视图：/data/user/0/... 在 guest 里照样可达，
        // 所以路径可以原样传进去，不需要做路径映射。
        // 参数依次是：模块根、入口链、数据根。
        //
        // ⚠️ **cwd 必须是插件根**。裸跑「DSH_HOME=数据根」时 dsh 的依赖解析会失败：
        // createRequire 的候选里有一条是 `join(process.cwd(), "package.json")`，
        // cwd 停在别处就只剩「从 DSH_HOME 推」这一条路，而数据根里没有 node_modules。
        // 我原先靠「在数据根里建 node_modules 软链」绕过去 —— 那是错的解法：
        // 数据根由 App 身份创建，软链要 App 有权限写，一旦 owner 不对（例如调试时被 root 建过）
        // 软链静默失败，表现为「插件加载成功但 0 个工具」，且日志里只有一句 cannot resolve。
        // 现在两道都上：cwd=插件根（保证解析）+ DSH_HOME=数据根（保证数据分家）。
        val command = "cd " + shellQuote(module.absolutePath) + " && exec node " +
            shellQuote(script.absolutePath) + " " + shellQuote(module.absolutePath) + " " +
            shellQuote(entry) + " " + shellQuote(dataRoot.absolutePath)
        // 必须用 startInteractive：startDetached 会把 stdout 泵进日志文件，桥就收不到答复了。
        return com.mcp.ProotEnvironment.startInteractive(context, command)
    }

    /**
     * 插件的数据根：**与代码分开**，升级/重装不会连带删掉用户数据。
     *
     * 为什么必须分家：dsh 插件普遍把 SQLite / 证据 / 日志放在 DSH_HOME 下。
     * 我们原先让 DSH_HOME = 插件目录，于是资产库落在 plugins/<id>/redteam ——
     * 用户升级插件（整目录替换）时，**全部靶标与资产一起没了**。
     * 现在固定落到 filesDir/dsh-data/<id>，插件目录可以随便重装。
     *
     * node_modules 用软链指回插件目录：插件按 DSH_HOME 找框架包，
     * 数据根里没有 node_modules 就解析不到（实测 createRequire 能穿过软链）。
     */
    private fun dataRootFor(context: Context, pluginId: String, root: File): File {
        val dir = File(File(context.filesDir, "dsh-data"), pluginId)
        runCatching {
            if (!dir.isDirectory) dir.mkdirs()
            val marker = File(dir, "package.json")
            if (!marker.isFile) {
                marker.writeText("{\"name\":\"dsh-data-" + pluginId + "\",\"version\":\"1.0.0\"}")
            }
            // 软链只当**兜底**，不是主路：依赖解析现在靠 cwd=插件根（见 startInProot）。
            //
            // 保留它的原因：万一将来某条加载路径不设 cwd，有软链还能救一次。
            // 但**失败不报错、不影响启动** ——
            // 数据根由 App 身份创建，如果它被别的身份建过（调试时用 root 建、或系统迁移），
            // App 就写不进去；为此让整个插件加载失败是本末倒置。
            val link = File(dir, "node_modules")
            val target = File(root, "node_modules")
            if (target.isDirectory && !link.exists()) {
                runCatching { java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath()) }
            }
        }.onFailure { e -> LogStore.w(TAG, "准备数据根失败 " + pluginId + ": " + (e.message ?: "")) }
        return dir
    }

    /** 单引号转义：路径里可能有空格或特殊字符。 */
    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** 插件被禁用 / 卸载 / 更新时调用。幂等。 */
    /**
     * 停掉某个插件的**全部**入口链进程。
     *
     * ⚠️ 键是 `pluginId#入口链`，不是 pluginId —— 早期写成 `bridges.remove(pluginId)`，
     * 于是一个都删不到：插件「禁用」后 node 进程还在跑，内存和端口都不释放。
     * 症状很安静（功能看起来正常），只有连着启用/禁用几次才会发现进程越积越多。
     */
    fun release(pluginId: String) {
        val keys = bridges.keys.filter { it == pluginId || it.startsWith(pluginId + "#") }
        for (key in keys) {
            bridges.remove(key)?.bridge?.let { b ->
                runCatching { b.stop() }
            }
        }
        forgetContributions(pluginId)
        // 终端是长活进程：插件卸载不关就是泄漏。
        DshHostServices.releasePlugin(pluginId)
        if (keys.isNotEmpty()) LogStore.i(TAG, "已停止 dsh 插件 " + pluginId + "（" + keys.size + " 条入口链）")
    }

    /**
     * 本机**真的实现**了的服务名（其余一律是桩）。
     *
     * 插件详情页拿它和插件的 inject 逐项对照，明确告诉用户：
     * 「这个插件要 X —— 本机已接」还是「本机没有，用到会返回空」。
     * 不这么写，用户只能靠「调一下看结果」猜，而那是最费时的一种排查。
     */
    val REAL_SERVICES: Set<String> = setOf("tools", "systemPrompt", "fs", "terminals", "subagents")

    /** 这个插件当前声明的服务依赖（插件详情页展示「它需要什么、本机有没有」）。 */
    fun servicesOf(pluginId: String): List<String> =
        bridges.entries.firstOrNull { it.key.startsWith(pluginId + "#") }?.value?.bridge?.services ?: emptyList()

    /**
     * 找一条回环 HTTP 路由（dsh 插件的 ctx.webServer.register）挂在哪个插件的端口上。
     *
     * 插件的界面半侧只监听 127.0.0.1 的随机端口；端口写在垫片 list 的 web.port 里，
     * 由 [DshPluginBridge.webPort] 读下来。页面手里只有路径（/redteam/api），所以这里按路由反查。
     */
    private fun portForRoute(path: String): Int {
        for ((_, cached) in bridges) {
            val b = cached.bridge
            if (!b.isRunning()) continue
            val hit = b.webRoutes.any { r ->
                if (r.kind == "exact") r.path == path else path.startsWith(r.path)
            }
            if (!hit) continue
            // 端口可能是 0：listen() 是异步的，刚 ready 那一瞬还取不到。这时重问一次。
            val port = if (b.webPort > 0) b.webPort else b.refreshWebPort()
            if (port > 0) return port
        }
        return 0
    }

    /**
     * 把页面发来的 POST 转给插件自己注册的回环路由（dsh 的 ctx.webServer）。
     *
     * 为什么必须由宿主代发：页面是 file:// 打开的，插件前端写的相对路径
     * `fetch('/redteam/api')` 会被解析成 file:///redteam/api，被 WebView 判越界拦掉；
     * 而且 file:// 源发 JSON POST 会触发 CORS 预检，插件 handler 对 OPTIONS 只回 405。
     *
     * @return `{"status":200,"body":"..."}` 或 `{"error":"..."}` 的 JSON 文本
     */
    fun webPost(path: String, body: String, timeoutMs: Int = 12_000): String {
        if (!path.startsWith("/")) {
            return buildJsonObject { put("error", "路径必须以 / 开头") }.toString()
        }
        val port = runCatching { portForRoute(path) }.getOrDefault(0)
        if (port <= 0) {
            return buildJsonObject {
                put("error", "没有插件注册这条 HTTP 路由（或插件未启用）: " + path)
                // 机器可读的代号：页面据此判断「不是 dsh 的路由」→ 交回真 fetch。
                // 页面自己也有根相对 fetch（桌面端的 /web/api/...），不能一律吃掉。
                put("code", "no_route")
            }.toString()
        }
        return try {
            val conn = java.net.URL("http://127.0.0.1:" + port + path).openConnection() as java.net.HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 3000
                conn.readTimeout = timeoutMs
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("Accept", "application/json")
                conn.outputStream.use { out -> java.io.OutputStreamWriter(out, Charsets.UTF_8).use { it.write(body) } }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                buildJsonObject {
                    put("status", code)
                    put("body", text)
                }.toString()
            } finally {
                runCatching { conn.disconnect() }
            }
        } catch (e: Exception) {
            buildJsonObject { put("error", "插件路由请求失败: " + (e.message ?: e.javaClass.simpleName)) }.toString()
        }
    }

    private class CachedBridge(val bridge: DshPluginBridge, val fingerprint: String)

    /**
     * 目录指纹：只统计 `lib/` 下的文件（名字 + 大小 + 修改时间）。
     *
     * 为什么不扫全目录：dsh 包里的 README / LICENSE 改了不影响行为，
     * 而把它们算进来会让「用户随手看个文档」触发一次插件重载（进程重启、会话丢失）。
     */
    private fun fingerprintOf(root: File): String {
        val lib = File(root, "lib")
        val files = lib.walkTopDown().filter { it.isFile }.sortedBy { it.path }.toList()
        if (files.isEmpty()) return "empty"
        return files.joinToString("|") { f ->
            f.relativeTo(root).path + ":" + f.length() + ":" + f.lastModified()
        }
    }
}
