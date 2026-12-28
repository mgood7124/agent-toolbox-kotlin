package com.mcp.memory

import android.content.Context
import androidx.fragment.app.FragmentActivity
import com.mcp.LogStore
import com.mcp.MainActivity
import com.mcp.SessionFragment
import com.mcp.data.LocalStore
import com.mcp.deepseek.AuthPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 每日回忆的**唯一入口**：手动点按钮、打开 App 自动补跑，都从这里走。
 *
 * 为什么要单独一层：回忆原来活在记忆页 Fragment 里，只有「打开记忆页」才可能触发。
 * 用户真正想要的是**什么都不用做** —— 每天打开 App 时把欠的回忆补上。而那一刻
 * 记忆页往往还没创建，所以调度必须脱离页面生命周期。
 *
 * 三条用户可见的规则：
 *  1. **自动只补今天之前**：打开 App 时处理最近一个还没总结的日期（最多回溯 7 天），
 *     今天的内容留到明天 —— 早上打开时今天还没聊几句，压出来的总结半天就过时；
 *     「先总结今天、用户继续聊」还会把同一个会话切成两半，后半段永远进不了记忆库。
 *  2. **自动不跳页、不留会话**：载体会话在后台建、后台发，**每个源会话一个**，
 *     跑完立刻删 —— 会话列表里不留任何「每日回忆」。
 *  3. **手动才看过程**：点按钮会切到载体会话，用户能看模型怎么压、怎么落库；
 *     最后一个载体跑完**保留**（用户可能正在读），下次回到前台由 [purgeStaleCarriers] 清。
 */
object RecallLauncher {

    /** 是否有一轮正在跑。手动按钮据此在「立即回忆 / 停止」之间切换。 */
    @Volatile
    var running: Boolean = false
        private set

    /** 运行中的一行进度（记忆页状态行直接用）。 */
    @Volatile
    var progress: String = ""
        private set

    @Volatile
    private var stopRequested = false

    /** 记忆页注册的进度回调；页面不在前台时为 null，不影响继续跑。 */
    @Volatile
    var onTick: ((String) -> Unit)? = null

    /** 自动触发的冷却：某个会话一直挂在生成中时，别每次回前台都全量扫一遍消息。 */
    private const val AUTO_COOLDOWN_MS = 3 * 60 * 1000L
    @Volatile
    private var lastAutoAt = 0L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 用户点了停止：当前这一轮收尾后不再挑下一个会话。 */
    fun requestStop() {
        if (!running) return
        stopRequested = true
        progress = "正在停止…"
        onTick?.invoke(progress)
    }

    /**
     * 跑一轮回忆。
     *
     * @param date  处理哪一天（手动=先补最近一个欠账日期、否则今天；自动=今天之前）
     * @param force 手动「全部重跑」：清掉该日进度重跑；自动与「立即回忆」都是 false（续跑）
     * @param jump  是否切到聊天页看过程。自动传 false（不抢焦点），手动传 true
     * @param onDone 结束回调（成功/中断都会调用，参数为 null 表示抛异常）
     * @return false 表示没能启动（会话页还没就绪、或已有一轮在跑）
     */
    fun launch(
        activity: FragmentActivity,
        date: String,
        force: Boolean,
        jump: Boolean,
        onDone: ((RecallRun.State?) -> Unit)? = null,
    ): Boolean {
        if (running) return false
        val frag = activity.supportFragmentManager
            .findFragmentByTag("TAB0") as? SessionFragment ?: return false
        val ctx = activity.applicationContext
        running = true
        stopRequested = false
        progress = ""
        if (jump) (activity as? MainActivity)?.switchToTab(0)
        scope.launch {
            var st: RecallRun.State? = null
            try {
                st = RecallRun.run(
                    ctx = ctx,
                    date = date,
                    force = force,
                    // 每个源会话一个独立载体：手动模式顺带打开窗口看过程，自动模式只建不开。
                    openCarrier = { d, idx, total, _ ->
                        frag.createRecallCarrier(d, idx, total, open = jump)
                    },
                    // 批量删除时先不刷列表：一轮下来会删几十个载体，每次 loadSessions
                    // 都是一次全量重建，主线程会被拖住。跑完统一刷一次（见 finally）。
                    closeCarrier = { sid -> frag.deleteRecallSession(sid, refresh = false) },
                    send = { sid, p -> frag.sendToSession(sid, p) },
                    busy = { sid -> frag.isSessionBusy(sid) },
                    onProgress = { msg ->
                        progress = msg
                        // 日志落盘放 IO：每个会话会触发 2~3 次，40 个会话就是上百次文件 I/O。
                        // 这条回调跑在主线程（Dispatchers.Main.immediate），直接写会和界面滚动抢帧。
                        scope.launch(Dispatchers.IO) { RecallProcessLog.append(ctx, stamp() + " " + msg + "\n") }
                        onTick?.invoke(msg)
                    },
                    // 手动模式保留最后一个成功的载体：用户正看着过程，当场删会把窗口关掉。
                    retainLastCarrier = jump,
                    shouldStop = { stopRequested },
                )
                MemoryPrefs.markRecalled(ctx, date, RecallRun.summary(st))
                RecallProcessLog.append(ctx, stamp() + " 本轮结束：" + RecallRun.summary(st) + "\n")
            } catch (e: Exception) {
                RecallProcessLog.append(ctx, stamp() + " 回忆中断：" + (e.message ?: e.toString()) + "\n")
                LogStore.w("RECALL", "回忆中断: " + e.message)
            } finally {
                running = false
                stopRequested = false
                // 载体是按 refresh=false 批量删的，这里统一把会话列表刷一次，
                // 否则用户切到会话页会看到一堆已经不存在的「每日回忆」。
                runCatching { frag.refreshSessionsFromDrawer(quiet = true) }
                onDone?.invoke(st)
                onTick?.invoke(progress)
            }
        }
        return true
    }

    /**
     * 打开 App / 回到记忆页时调用：开关开着就补一次。
     *
     * 只处理今天之前的日期，且同一轮跑完（finished）就不再自动重跑 —— 否则每次回前台都会
     * 把新会话追加总结一遍，库里同一天堆出十几条日记。用户想立刻总结今天，
     * 点「立即回忆」（续跑，跳过已完成的会话）。
     */
    fun maybeAutoRun(activity: FragmentActivity) {
        if (running) return
        val ctx = activity.applicationContext
        if (!MemoryPrefs.recallAuto(ctx)) return
        // 记忆库总开关关着时，mind_save 会直接拒绝写入（见 MemoryTools）：照跑一轮只会
        // 把当天的会话全部标记成「已处理」，库里一条没有，还白烧一遍 token。
        if (!MemoryPrefs.isEnabled(ctx)) return
        val now = System.currentTimeMillis()
        if (now - lastAutoAt < AUTO_COOLDOWN_MS) return
        // 每轮之前先收走上次留下的载体（手动模式保留的那个、以及没跑完的残留）。
        purgeStaleCarriers(activity)
        val date = autoTargetDate(ctx)
        if (date.isBlank()) return
        if (launch(activity, date, force = false, jump = false)) lastAutoAt = now
    }

    /** 自动回忆最多往回补几天。再久的内容多半已经没人在意，而逐日扫盘的开销是实打实的。 */
    const val MAX_BACKFILL_DAYS = 7

    /**
     * 自动回忆处理哪一天：**今天之前、最近一个还没做完的日期**。
     *
     * 核心约束是「不碰今天」：自动触发发生在打开 App 时，今天的会话可能才聊了一半 ——
     * 提前总结一次，之后继续聊的内容明天不会再被处理（该日期已 finished），
     * 一个会话就被切成两半，后半段永远进不了记忆库。
     *
     * 但也不能只认昨天：用户周末两天没打开 App，那两个日期就永久丢了。所以从昨天
     * 往前找最多 [MAX_BACKFILL_DAYS] 天，返回第一个「有会话且没跑完」的日期。
     * 正常情况下这个循环第一次就命中昨天，成本只是读一个状态文件。
     *
     * 返回空串表示没有欠账。
     */
    fun autoTargetDate(ctx: Context): String {
        // 一次读盘、循环内复用：这段跑在主线程的 onResume 里，逐日调 daySessionIds
        // 会把会话列表解析 7 遍。
        val tag = LocalStore.backendTag(AuthPrefs(ctx).getBackend())
        val all = runCatching { LocalStore.loadSessions(ctx, tag) }.getOrDefault(emptyList())
        for (daysAgo in 1..MAX_BACKFILL_DAYS) {
            val d = MemoryRecall.dateLabel(daysAgo)
            val st = RecallRun.load(ctx, d)
            if (st.finished) continue
            if (MemoryRecall.daySessionIdsIn(all, d).any { !st.done.contains(it) }) return d
        }
        return ""
    }

    /**
     * 清掉残留的回忆载体会话。
     *
     * 正常情况下载体跑完就删（见 [RecallRun.run]），会留下记录只有两种情况：
     * 自动模式那一轮没跑完（超时/发送失败，载体会话里可能还有模型在写），
     * 或手动模式跑完保留最后一个供回看。
     *
     * 两种都是临时的：回到前台时统一收走，只放过**此刻正被打开**的那一个 ——
     * 否则会把用户眼前的窗口关掉。
     *
     * 这也意味着手动模式留下的那条「每日回忆」，用户切走后就没了；
     * 想看历史过程请用记忆页的「过程」弹窗（逐会话结果都在那里）。
     */
    fun purgeStaleCarriers(activity: FragmentActivity) {
        if (running) return
        val frag = activity.supportFragmentManager
            .findFragmentByTag("TAB0") as? SessionFragment ?: return
        val ctx = activity.applicationContext
        val tag = LocalStore.backendTag(AuthPrefs(ctx).getBackend())
        val stale = runCatching { LocalStore.loadSessions(ctx, tag) }.getOrDefault(emptyList())
            .filter { it.title.startsWith(MemoryRecall.TITLE_PREFIX) }
            .filter { !frag.isSessionOpen(it.id) }
            .map { it.id }
        stale.forEach { frag.deleteRecallSession(it) }
    }

    private fun stamp(): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date())
}
