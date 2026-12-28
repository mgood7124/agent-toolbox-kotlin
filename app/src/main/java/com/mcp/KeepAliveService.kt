package com.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 保活前台服务：把「有活要干」的进程抬到前台优先级，避免切后台/熄屏后被系统回收。
 *
 * 覆盖两类场景，任一成立就保持运行，全部失效后自动停掉（不做无脑常驻）：
 *  1. 长任务：有活跃流式会话或后台异步任务在跑；
 *  2. 常驻服务：本地 Web API / OpenAI 兼容端点开启，需要退到后台仍可访问。
 *
 * 为什么必须有它：Android 8+ 后台进程被限流、Doze 掐网络，长任务跑到一半就断；
 * 12+ 更是直接冻结后台进程。前台服务 + 唤醒锁是唯一合规且不依赖厂商白名单的手段。
 *
 * 设计取舍：
 *  - 仅在前台服务存活期间持 PARTIAL_WAKE_LOCK（熄屏时 CPU 仍可跑完流式回复）；
 *  - 通知用最低优先级渠道，无声音/横幅，并带「停止」按钮；
 *  - 幂等：重复 start 只重新评估，不叠加实例或唤醒锁。
 */
class KeepAliveService : Service() {

    companion object {
        private const val CHANNEL_ID = "mcp_keepalive"
        private const val NOTIFICATION_ID = 0x4B41
        private const val EXTRA_REASON = "reason"

        /** 当前是否有服务实例在跑（供设置页展示状态）。 */
        @Volatile var isRunning: Boolean = false
            private set

        /** 最近一次启动原因（写进通知文案，让用户知道为什么在跑）。 */
        @Volatile var lastReason: String = ""
            private set

        /**
         * 启动/停止的唯一入口：按「现在到底有没有活」决定。
         *
         * 调用点：会话流起止、异步任务提交、Web 服务启停。全部走这里，
         * 避免各写一套判断后互相打架。
         */
        fun refresh(context: Context) {
            // 「聊天页常驻」受用户开关控制：关掉就当它不在前台。
            // 别的活（生成中/后台任务/服务）不受这个开关影响 —— 那是硬需求。
            val reason = activeReasonNow().let { r ->
                if (r == "聊天页常驻" && !chatAliveEnabled(context)) null else r
            }
            if (reason == null) {
                stop(context)
                return
            }
            lastReason = reason
            val intent = Intent(context, KeepAliveService::class.java)
                .putExtra(EXTRA_REASON, reason)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                // Android 12+ 后台启动前台服务受限：不强行拉起，等用户回前台再补。
                LogStore.w("KEEPALIVE", "前台服务启动失败（可能处于后台限制）: " + (e.message ?: e::class.simpleName))
            }
        }

        /** 主动停止（用户点通知或设置页的「停止」。 */
        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, KeepAliveService::class.java)) }
        }

        /** 偏好键：聊天页常驻（用户可关）。存 tab_bar_mode，与主题/导航同轴。 */
        const val PREF_KEEP_CHAT_ALIVE = "keep_chat_alive"

        /**
         * 聊天页是否停在某个会话上（由 SessionFragment 维护）。
         *
         * 为什么交给 Fragment 报而不是服务自己猜：只有它知道「用户此刻把哪个会话摆在前台」。
         */
        @Volatile var chatVisible: Boolean = false

        /** 用户是否开了「聊天页常驻」。缺省开：这正是绝大多数人要的行为。 */
        fun chatAliveEnabled(context: Context): Boolean =
            context.getSharedPreferences(MainActivity.PREF_TAB_MODE, Context.MODE_PRIVATE)
                .getBoolean(PREF_KEEP_CHAT_ALIVE, true)

        /** 当前需要保活的原因；null 表示没活要干。 */
        internal fun activeReasonNow(): String? {
            if (StreamTaskManager.hasAnyActive()) return "会话生成中"
            if (AsyncTaskManager.list().any { it.status == AsyncTaskStatus.RUNNING }) return "后台任务运行中"
            if (WebApiServer.isRunning()) return "Web 服务运行中"
            // 调度台心跳开着且有活等着推进：把进程抬到前台优先级，否则熄屏后心跳会被冻结。
            // 这是 Super Agent「持久性」在手机上能做到的那一层 —— 不是云端常驻，只是别让它被掐。
            if (RouterPulse.hasPendingWorkNow()) return "调度台待推进"
            // 配了文件监视也算「有活」：否则熄屏后它会被冻结，改完代码半小时才反应。
            if (CodeWatch.isConfiguredNow()) return "监视文件变动中"
            // 聊天页停在某个会话上：系统会在低内存时把整页 Activity 销毁（真机日志：
            // wm_destroy_activity reason=low-mem），回来时 WebView 池已跟着没了 ——
            // 表现为「切一下后台回来就重载」。抬到前台优先级是唯一合规的防法。
            // 只在聊天页真的开着时才算：用户退到会话列表就不该常驻。
            if (chatVisible) return "聊天页常驻"
            return null
        }

        /** 建通知渠道（幂等）。渠道建好后重要性只能由用户改，故只在首次生效。 */
        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val mgr = context.getSystemService(NotificationManager::class.java) ?: return
            if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
            val ch = NotificationChannel(CHANNEL_ID, "后台运行", NotificationManager.IMPORTANCE_MIN).apply {
                description = "会话生成、后台任务或本地服务运行期间保持应用存活"
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
            }
            mgr.createNotificationChannel(ch)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var pollJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ensureChannel(this)
        startForeground(NOTIFICATION_ID, buildNotification(lastReason.ifBlank { "应用运行中" }))
        acquireWakeLock()
        // 自检：每 5 秒重算一次「还有没有活」。任务结束/服务停止后自动退出前台，
        // 避免进程被一条没人要的通知永久钉在前台（那才是耗电元凶）。
        pollJob = scope.launch {
            while (isActive) {
                delay(5_000)
                val reason = activeReasonNow()
                if (reason == null) {
                    LogStore.i("KEEPALIVE", "已无活跃任务，自动停止保活")
                    stopSelf()
                    break
                }
                if (lastReason != reason) {
                    lastReason = reason
                    notify(buildNotification(reason))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val reason = intent?.getStringExtra(EXTRA_REASON) ?: lastReason
        if (reason.isNotBlank()) {
            lastReason = reason
            notify(buildNotification(reason))
        }
        // START_STICKY：被系统回收后尝试重建。若重建时其实没活要干，轮询会立刻 stopSelf。
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        pollJob?.cancel()
        releaseWakeLock()
        // ⚠️ 必须显式退出前台：stopSelf() 之后系统等 onDestroy 里的 stopForeground，
        // 不调就超时 → 系统抛 RemoteServiceException$ForegroundServiceDidNotStopInTimeException
        // （真机 15:08:39 崩溃：A foreground service of type dataSync did not stop within its timeout）。
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    private fun buildNotification(reason: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getBroadcast(
            this, 1,
            Intent(this, KeepAliveStopReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(reason)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .addAction(0, "停止", stopIntent)
            .build()
    }

    private fun notify(n: Notification) {
        runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, n) }
    }

    /** 只持 PARTIAL：熄屏时 CPU 继续跑，不用亮屏；带超时兜底防泄漏。 */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mcp:keepalive").apply {
            setReferenceCounted(false)
            runCatching { acquire(60 * 60 * 1000L) }
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }
}

/** 通知上的「停止」：只停保活服务，不碰正在跑的任务（用户可回应用里停止）。 */
class KeepAliveStopReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        KeepAliveService.stop(context)
    }
}
