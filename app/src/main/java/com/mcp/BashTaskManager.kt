package com.mcp

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID

/**
 * 后台 Bash 任务管理器。
 *
 * 用于管理通过 run_bash_bg 启动的长期运行任务（HTTP 服务器、监听脚本等）。
 * 每个任务有独立的日志文件，支持查询状态、停止、获取日志。
 */
object BashTaskManager {

    private val tasks = ConcurrentHashMap<String, BashTask>()

    data class BashTask(
        val taskId: String,
        var pid: Int,
        val logFile: File,
        val startedAt: Long = System.currentTimeMillis(),
        var status: TaskStatus = TaskStatus.RUNNING,
        var exitCode: Int? = null,
        /**
         * 发起它的会话 id（后台任务启动时的执行上下文）。
         *
         * 有了它，任务结束才知道该把回执投给谁——后台任务**不阻塞**本轮，
         * 等它退出时发起方早就说完了；没有归属就等于把结果扔进虚空。
         * 拿不到（工具页手动执行）则不投回执，只留日志。
         */
        val sessionId: String? = null
    ) {
        /** 承载任务的常驻 PRoot 进程（宿主侧），用于监控退出与停止。 */
        @Volatile var process: Process? = null
    }

    enum class TaskStatus {
        RUNNING,
        DONE,
        FAILED,
        KILLED
    }

    /**
     * 等待进程退出用的共享线程池（守护线程，上限 [WAITER_POOL_SIZE]）。
     *
     * 此前是**每个任务 new 一个 Thread**，两个问题：非守护线程会让「有后台 bash 任务」的
     * 手机杀不掉进程；线程数随任务数线性增长且从不回收。现在统一走这里，超出上限的等待
     * 排队而不是继续开线程——排队不丢任务，而 run_bash_bg 本身是低频操作。
     */
    private val waitPool: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newFixedThreadPool(WAITER_POOL_SIZE) { r ->
            Thread(r, "bash-task-waiter").apply { isDaemon = true }
        }

    /** 并发等待上限：手机内存受限，4 条足够（每个等待线程只是阻塞在 waitFor）。 */
    private const val WAITER_POOL_SIZE = 4

    /** 启动一个后台任务（常驻 PRoot 进程，立即返回）。 */
    fun startTask(context: Context, script: String): BashTask {
        val taskId = "bg_${UUID.randomUUID().toString().take(8)}"
        val logDir = File(context.filesDir, "bash_tasks")
        logDir.mkdirs()
        // 顺手清理：终态超期任务 + 内存中已无对应任务的孤儿日志。
        // 原先 cleanFinished 既没有调用点、也只清内存不删盘，任务 ID 又随机，
        // 导致 bash_tasks 目录只增不减。启动新任务时兜一次，保证有写入就一定有回收。
        runCatching { cleanFinished(context) }
        val logFile = File(logDir, "$taskId.log")
        logFile.writeText("[TASK_START] $taskId\n")

        // 直接在常驻进程内前台运行用户脚本，进程本身即后台任务。
        // 不再包装 nohup + wait：--kill-on-exit 会让子进程随父进程退出被连带，
        // 而 wait 会把启动卡到 300 秒超时，两者都会让服务器类任务无法长驻。
        // 先按 root 状态选后端（root 模式 + 可用 su → 原生 chroot，否则 PRoot）。
        CapabilityRegistry.selectBackend(context)
        val process = Seams.Subprocess.current.start(context, script, logFile)

        val task = BashTask(
            taskId = taskId,
            // 后台任务改由宿主侧常驻 PRoot 进程承载，guest 内已无独立可展示 pid。
            pid = -1,
            logFile = logFile,
            // 归属在**启动那一刻**取：工具执行期上下文只在那一刻还在，
            // 等进程退出再问就只剩全局兜底值，多会话并发下会投错人。
            sessionId = com.mcp.ptc.currentSessionId()
        )
        task.process = process
        tasks[taskId] = task

        // 共享池里排队等进程退出，回填终态供 bash_task_status 查询。
        waitPool.execute {
            val code = process.waitFor()
            runCatching { process.destroy() }
            tasks[taskId]?.let {
                if (it.status == TaskStatus.RUNNING) {
                    it.status = if (code == 0) TaskStatus.DONE else TaskStatus.FAILED
                    it.exitCode = code
                }
            }
            LogStore.i("BASH_TASK", "后台任务退出: $taskId code=$code")
            notifyFinished(tasks[taskId], code)
        }

        LogStore.i("BASH_TASK", "启动后台任务: $taskId, pid=${task.pid}")
        return task
    }

    /**
     * 后台任务退出后把回执投回它的会话（与子 Agent 结算**同一套三件事**）。
     *
     * 为什么后台命令要跟子 Agent 同一条路：它们是同一类东西——不阻塞本轮、
     * 在别处跑完、跑完需要有人知道。此前后台命令只往 [LogStore] 写一行，
     * 模型只能靠轮询 bash_task_status 才看得见，用户则什么都看不到。
     *
     * 投递三件套：模型下一轮看得见、界面有卡片、父会话自己续跑。
     */
    private fun notifyFinished(task: BashTask?, exitCode: Int) {
        val t = task ?: return
        val sid = t.sessionId?.takeIf { it.isNotBlank() } ?: return
        val status = when (t.status) {
            TaskStatus.DONE -> "completed"
            TaskStatus.KILLED -> "aborted"
            else -> "error"
        }
        val tail = runCatching { getLogs(t.taskId, lines = 20) }.getOrNull().orEmpty().ifBlank { "(无输出)" }
        val head = when (t.status) {
            TaskStatus.DONE -> "后台命令 " + t.taskId + " 已完成（退出码 " + exitCode + "）"
            TaskStatus.KILLED -> "后台命令 " + t.taskId + " 已被停止"
            else -> "后台命令 " + t.taskId + " 失败（退出码 " + exitCode + "）"
        }
        val text = buildString {
            append(head).append("\n\n")
            append("这是你此前启动的后台命令的收尾输出（末尾 ")
            append(tail.lines().count { it.isNotBlank() }).append(" 行）：\n").append(tail)
            append("\n\n—— 后台任务回执（一次性）。要继续处理就接着做，做完用一句话向用户汇报；")
            append("若结果不足以推进，说明还缺什么。")
        }
        com.mcp.agent.subagent.AppSubagentBridge.publish(
            sid,
            text,
            com.mcp.agent.subagent.AgentNoticeInfo(
                originId = t.taskId,
                label = "后台命令 " + t.taskId,
                status = status,
                kind = "bash-task",
                summary = head,
            ),
        )
    }

    /** 获取任务状态 */
    fun getTask(taskId: String): BashTask? = tasks[taskId]

    /** 更新任务状态（由外部定期刷新或由 Proot 进程退出时回调） */
    fun updateStatus(taskId: String, status: TaskStatus, exitCode: Int? = null) {
        tasks[taskId]?.let {
            it.status = status
            it.exitCode = exitCode
            LogStore.i("BASH_TASK", "更新任务状态: $taskId -> $status")
        }
    }

    /** 停止任务（宿主侧终止承载它的 PRoot 进程，连带结束 guest 内服务器进程）。 */
    fun killTask(taskId: String, context: Context): Boolean {
        val task = tasks[taskId] ?: return false
        if (task.status != TaskStatus.RUNNING) return false

        // 先置终态再终止：监控线程 waitFor() 返回时看到已非 RUNNING，不会覆盖为 FAILED。
        task.status = TaskStatus.KILLED
        task.exitCode = 137
        task.process?.let { p -> runCatching { p.destroyForcibly() } }
        LogStore.i("BASH_TASK", "停止任务: $taskId")
        return true
    }

    /** 获取任务日志 */
    fun getLogs(taskId: String, lines: Int = 100): String? {
        val task = tasks[taskId] ?: return null
        if (!task.logFile.exists()) return "(日志文件不存在)"
        return try {
            // 从文件末尾按块回读最后 N 行：后台任务日志可持续增长到几百 MB，旧实现
            // readLines() 先把整份日志读进内存再 takeLast，像 tail 这类探活调用会直接 OOM。
            com.mcp.core.io.StreamingText.tailLines(task.logFile, lines).joinToString("\n")
        } catch (e: Exception) {
            "读取日志失败: ${e.message}"
        }
    }

    /** 获取所有任务 */
    fun listTasks(): Map<String, BashTask> = tasks.toMap()

    /**
     * 清理已完成/已停止的任务（超过 1 小时）。
     *
     * 同时回收磁盘日志：一是被移除任务自己的 <id>.log，二是内存中已无对应任务的
     * 孤儿日志（App 重启后 tasks 表清空，旧日志就再也没人认领了）。
     * 正在 RUNNING 的任务日志永远不会被删。
     */
    fun cleanFinished(context: Context, maxAgeMs: Long = 3600_000L) {
        val now = System.currentTimeMillis()

        // 1) 内存条目：移除终态且超期的任务，记下其日志文件待删
        val expiredLogs = mutableListOf<File>()
        tasks.entries.removeAll { (_, task) ->
            val finished = task.status == TaskStatus.DONE ||
                task.status == TaskStatus.KILLED ||
                task.status == TaskStatus.FAILED
            val expired = finished && (now - task.startedAt) > maxAgeMs
            if (expired) expiredLogs.add(task.logFile)
            expired
        }

        // 2) 磁盘：删掉已移除任务的日志
        expiredLogs.forEach { f -> runCatching { f.delete() } }

        // 3) 磁盘：清孤儿日志（内存无对应任务，且文件本身已够旧）
        val aliveNames = tasks.values.map { it.logFile.name }.toHashSet()
        File(context.filesDir, "bash_tasks").listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".log") &&
                f.name !in aliveNames &&
                (now - f.lastModified()) > maxAgeMs
            ) {
                runCatching { f.delete() }
            }
        }

        LogStore.i("BASH_TASK", "清理过期任务完成，删除日志 ${expiredLogs.size} 个，当前存活 ${tasks.size} 个")
    }

    /** 重启任务（先停止再启动） */
    fun restartTask(taskId: String, context: Context, script: String): BashTask? {
        killTask(taskId, context)
        return startTask(context, script)
    }

    /**
     * 进程退出时兜底清理**全部**后台 bash 任务。
     *
     * 为什么需要它：这些任务由常驻 PRoot / chroot 进程承载。进程本身是 App fork 出来的，
     * 系统回收 App 时会以 SIGKILL 杀掉整个进程组（所以退出后通常看不到 java 残留）；
     * 但 App 在 `Activity.onDestroy` 里只是结束自己的协程，**没有显式销毁这些 Process 对象**。
     * 一旦 ROM 不按进程组杀（或 shell 用 setsid 脱离），guest 里的 Java / Gradle 就会散落在外，
     * 最直观的证据就是 `GradleDaemon` 在 App 退出后仍以 PPID=1 存活。
     *
     * 这里在每个仍在 RUNNING 的任务上调用 [killTask]：宿主侧 PRoot 进程被销毁后，
     * 它ptrace/拦截下的全部 guest 进程（java、node、chromium）一并退出。
     */
    fun killAllForAppExit(context: Context) {
        val running = tasks.values.filter { it.status == TaskStatus.RUNNING }.map { it.taskId }
        if (running.isEmpty()) return
        LogStore.w("BASH_TASK", "应用退出：回收 ${running.size} 个仍在运行的后台任务")
        running.forEach { taskId -> runCatching { killTask(taskId, context) } }
    }
}