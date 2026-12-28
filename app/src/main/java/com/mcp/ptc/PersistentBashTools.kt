package com.mcp.ptc

import android.content.Context
import com.mcp.CapabilityRegistry
import com.mcp.PersistentShellProvider
import com.mcp.Seams
import com.mcp.current
import com.mcp.requireStr
import com.mcp.toolbox.ToolDef
import com.mcp.toolbox.tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 持久 shell 的进程注册表：**按会话分桶**。
 *
 * 语义是 deepseek-harness 极简模式 `persistent-bash` 的「一个会话一个 shell」——
 * `cd /data/work`、`export FOO=1`、后台 job 只对本会话可见。
 *
 * 此前是全局唯一实例：多会话并发时 A 的 `cd` 会让 B 的下一条命令跑在 A 的目录里，
 * A 导出的变量会污染 B，A 的 `export`/`cd` 状态还会被别的会话的
 * `persistent_bash_reset` 一起丢掉。改为 sid 分桶后各会话互不影响。
 *
 * 无会话归属的调用（工具页手动执行、微信渠道等）落到 [DEFAULT_KEY] 共享桶——
 * 那里本来就没有「会话」概念，保持单实例即可。
 *
 * 由 [com.mcp.preset.PresetRuntime] 在切换到极简/PTC 预设时 [activate]（把
 * [Seams.Shell] 换成 [SessionScopedPersistentShell]），切回时 [deactivate] 销毁进程。
 */
object PersistentShellRegistry {

    /** 无会话归属时的共享桶 key。 */
    private const val DEFAULT_KEY = ""

    private val providers = java.util.concurrent.ConcurrentHashMap<String, PersistentShellProvider>()

    private fun keyOf(sessionId: String?): String = sessionId?.takeIf { it.isNotBlank() } ?: DEFAULT_KEY

    /** 取本会话的持久 shell（不存在则创建）。 */
    fun get(sessionId: String?): PersistentShellProvider =
        providers.computeIfAbsent(keyOf(sessionId)) { PersistentShellProvider() }

    /** 兼容无会话上下文的调用点。 */
    fun get(): PersistentShellProvider = get(null)

    /** 重启**本会话**的持久 shell（丢弃该会话的 cwd / 变量 / 后台 job）。 */
    fun reset(sessionId: String?) {
        providers.remove(keyOf(sessionId))?.destroy()
    }

    /** 兼容无会话上下文的调用点。 */
    fun reset() = reset(null)

    /** 销毁全部会话的持久 shell（退出持久模式时用）。 */
    fun resetAll() {
        providers.keys.toList().forEach { providers.remove(it)?.destroy() }
    }

    /** 已登记的会话桶数量（诊断 / 测试用）。 */
    val sessionCount: Int get() = providers.size

    /** 极简模式启用：能力接缝切换到**按会话分发**的持久实现。 */
    fun activate() {
        CapabilityRegistry.usePersistentShell(SessionScopedPersistentShell)
    }

    /** 退出极简模式：销毁长活进程并把接缝切回当前选定的（proot / 原生）后端。 */
    fun deactivate() {
        resetAll()
        CapabilityRegistry.resetShellToSelected()
    }
}

/**
 * 会话级持久 shell 接缝：能力接缝指向本对象，每次调用按「当前执行所属会话」
 * 解析出对应的长活进程。
 *
 * 必须这样转发而不能直接 `CapabilityRegistry.usePersistentShell(PersistentShellRegistry.get())`：
 * 接缝是**进程级单值**，直接挂某个会话的实例等于把它共享给所有会话。
 */
object SessionScopedPersistentShell : com.mcp.ShellProvider {
    override val id = "persistent-proot"

    private fun target(): PersistentShellProvider = PersistentShellRegistry.get(currentSessionId())

    /** 仅供单测断言路由用：暴露「当前执行会话会路由到哪个实例」。 */
    internal fun peekForTest(): PersistentShellProvider = target()

    override val lastError: String? get() = target().lastError

    override fun isReady(ctx: Context): Boolean = target().isReady(ctx)

    override suspend fun ensureInitialized(ctx: Context, onProgress: (String) -> Unit): Boolean =
        target().ensureInitialized(ctx, onProgress)

    override fun execute(
        ctx: Context,
        script: String,
        timeoutSeconds: Long,
        onLine: ((String) -> Unit)?,
    ): com.mcp.ShellResult = target().execute(ctx, script, timeoutSeconds, onLine)

    override fun status(ctx: Context): String = target().status(ctx)
}

/**
 * `run_bash_persistent`：极简模式的主工具（对应 dsh 的 persistent-bash）。
 *
 * 与 `run_bash` 的差异只有一点——**进程不销毁**：
 * `cd /data/work` 之后下一次调用仍在该目录，`export FOO=1` 之后仍可见，
 * 后台 `&` 启动的进程也不会被回收。代价是状态会累积，需要时可用
 * `persistent_bash_reset` 重启。
 */
fun runBashPersistent(context: Context): ToolDef = tool("run_bash_persistent") {
    description = """
        在**持久 bash 会话**中执行命令：同一个 shell 进程跨调用存活，cd / export / shell 函数 / 后台 job 都会保留到下一次调用。
        适合「先 cd 进项目目录，再连续执行多条命令」这类需要保持工作目录的任务。
        超时 300 秒、输出上限 4MB——长任务请用 run_bash_bg；一次性无状态命令用 run_bash 亦可。
        状态被搞乱时（比如 cd 到了不存在的目录、变量污染）用 persistent_bash_reset 重启会话。
    """.trimIndent()
    string("script") {
        description = "要执行的 Bash 脚本内容"
        multiLine = true
    }
    integer("timeout_seconds") {
        description = "超时秒数，默认 300，上限 3600"
        required = false
        default(300)
    }
    handler { args ->
        withContext(Dispatchers.IO) {
            runCatching {
                val script = args.requireStr("script", "run_bash_persistent")
                val timeout = args["timeout_seconds"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 300L
                val shell = PersistentShellRegistry.get(currentSessionId())
                if (!shell.isReady(context)) {
                    runBlocking { shell.ensureInitialized(context) }
                }
                if (!shell.isReady(context)) {
                    return@runCatching buildJsonObject {
                        put("error", "持久 shell 未就绪: ${shell.lastError ?: "PRoot 环境可能尚未安装完成"}")
                    }.toString()
                }
                val res = shell.execute(context, script, timeout.coerceIn(1, 3600), null)
                when {
                    res.timedOut -> buildJsonObject {
                        put("error", "超时（${timeout}秒），会话已重启")
                        put("partial_output", res.output)
                    }.toString()
                    res.exitCode == 0 -> res.output.ifEmpty { "(无输出)" }
                    else -> buildJsonObject {
                        put("exit_code", res.exitCode)
                        put("output", res.output)
                    }.toString()
                }
            }.getOrElse { e ->
                buildJsonObject {
                    put("error", "持久 bash 执行失败: ${e.message?.take(300)}")
                }.toString()
            }
        }
    }
}

/** 查询持久 shell 会话状态（进程是否存活、PID）。 */
fun persistentBashStatus(context: Context): ToolDef = tool("persistent_bash_status") {
    description = "查询持久 bash 会话状态：是否就绪、PID，以及当前能力接缝指向的 Provider。"
    handler { _ ->
        val sid = currentSessionId()
        val shell = PersistentShellRegistry.get(sid)
        buildJsonObject {
            put("status", shell.status(context))
            put("ready", shell.isReady(context))
            put("session_id", sid ?: "(无会话)")
            put("active_shell_provider", Seams.Shell.current.id)
        }.toString()
    }
}

/** 重启持久 bash 会话（丢弃全部 cwd / 变量 / 后台 job 状态）。 */
fun persistentBashReset(context: Context): ToolDef = tool("persistent_bash_reset") {
    description = "重启持久 bash 会话：销毁当前长活进程，下次调用时重新拉起，工作目录回到 /root、自定义变量清空。"
    handler { _ ->
        val sid = currentSessionId()
        PersistentShellRegistry.reset(sid)
        buildJsonObject {
            put("reset", true)
            put("session_id", sid ?: "(无会话)")
            put("message", "本会话的持久 bash 已销毁，下次 run_bash_persistent 调用会重新拉起（cwd=/root）")
        }.toString()
    }
}
