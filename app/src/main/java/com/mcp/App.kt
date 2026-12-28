package com.mcp

import android.app.Application
import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

/**
 * 进程级初始化入口。
 *
 * 存在的理由只有一个：**把 DayNight 模式在 Activity 创建之前定好**。
 *
 * 之前是在 MainActivity.onCreate 里调 AppCompatDelegate.setDefaultNightMode()：
 * 那时 Activity 已经创建（super.onCreate 之后），模式一变就会触发异步 recreate ——
 * 于是同一个界面里出现「一部分 View 用旧主题、一部分用新主题」的混色，
 * 表现为抽屉里浅底配浅灰标题、设置页浅底配黑卡片，点进会话重建一次后才正常。
 *
 * 放到 Application.onCreate 里，Activity 还没出生，配置就已经是最终值，
 * 既不触发重建，也不存在中间态。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        appContext = this
        applySavedNightMode(this)
        // 五个宿主注入点必须在任何消费方之前接好。不要放进 runCatching：
        // 用户没配置由 provider 返回 null / Noop 提示；这里失败则说明框架漏注册，
        // 吞掉只会让某条渠道悄悄少一段提示词，正是本次重构要消除的问题。
        com.mcp.composition.ServiceWiring.ensureRegistered(this)
        // 调度台心跳（Super Agent 的主动性）：用户开着才起线程，默认关。
        // 放在这里而不是 Activity 里：它是进程级的，切页面/关界面不该决定它跑不跑。
        runCatching { RouterPulse.startIfEnabled(this) }
            .onFailure { android.util.Log.w("ROUTER", "心跳启动失败", it) }
        // 文件变动监视（事件驱动的那一条）：用户配了目录才起线程，默认不配。
        runCatching { CodeWatch.startIfConfigured(this) }
            .onFailure { android.util.Log.w("ROUTER", "文件监视启动失败", it) }
        // 微信推送（App 会话里正在生成的工具调用 → 微信）：必须在 App.onCreate 注册。
        // 此前只在设置页 onViewCreated 注册 —— 重启后没进过设置页就一条都不推。
        runCatching { com.mcp.wechat.WeixinPushBridge.ensureRegistered(this) }
            .onFailure { android.util.Log.w("Weixin", "微信推送注册失败", it) }
        // 编辑历史（EditHistory）的全局裁剪：每个文件只留最近 20 版。
        // 为什么在启动时后台扫一次：record() 的「先重建再裁剪」只对**还会被再改一次**的文件生效，
        // 之前进程留下的、再也没被改过的目录永远不会走到 record —— 那些旧版本会一直躺在盘上
        // （实测 2392 个目录 357MB，只涨不删）。放后台线程：扫盘不该拖慢冷启动。
        runCatching {
            Thread {
                runCatching {
                    val (n, freed) = com.mcp.EditHistory.pruneAll(this)
                    if (n > 0) android.util.Log.i("EDIT_HISTORY", "裁剪旧快照 " + n + " 个，释放 " + (freed / 1024) + " KB")
                }.onFailure { android.util.Log.w("EDIT_HISTORY", "裁剪失败", it) }
            }.apply { isDaemon = true; name = "edit-history-prune"; start() }
        }.onFailure { android.util.Log.w("EDIT_HISTORY", "裁剪线程启动失败", it) }
    }

    /**
     * 系统内存压力回调 —— **这是「切后台 Activity 就被销毁」的唯一正确解法地点**。
     *
     * ## 真机证据（不是推测）
     *
     * 本机 MIUI / Android 16，系统 15GB 内存已用 14.3GB、仅剩 755MB，而本进程
     * PSS 891MB。系统 events 缓冲区里的记录是：
     *
     *   wm_on_stop_called    STOP_ACTIVITY_ITEM
     *   wm_destroy_activity  [.., com.mcp/.MainActivity, low-mem]   ← 0.2~6 秒后
     *   wm_on_resume_called  RESUME_ACTIVITY                          ← 用户回来
     *
     * **每次都是 `low-mem`**，进程 pid 全程未变（30935）—— 所以不是进程被杀、
     * 也不是用户手动返回把 Activity 关了，而是系统判定内存不足后直接销毁 Activity。
     * Activity 一没，挂在它上面的聊天页 WebView 就失去宿主，回来只能冷加载。
     *
     * ## 为什么必须在这里接住
     *
     * 系统在销毁 Activity **之前**会先调 onTrimMemory，这是「主动让位」的唯一窗口。
     * 本 App 原先一个 trim 回调都没有（全仓 grep onTrimMemory 零命中），
     * 于是系统没有别的办法，只能直接销毁。接住它 = 把资源还回去 = 系统不必销毁。
     *
     * ## 分级处置（只在真的紧时才动，避免正常切后台被误伤）
     *
     *  - [TRIM_MEMORY_RUNNING_LOW] 及以上：只裁日志缓冲（最便宜、无副作用）；
     *  - [TRIM_MEMORY_UI_HIDDEN]：再淘汰闲置会话态与闲置 WebView 池项。
     *    注意这一级**恰好就是「用户切到后台」**，也正是 Activity 被销毁的前一刻。
     *
     * 三处淘汰都遵守同一条铁律：**不碰当前会话、不碰正在生成的流**。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        runCatching {
            if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                // 最便宜的一档：日志是纯缓存，裁掉不影响任何行为。
                com.mcp.LogStore.trimTo(40)
            }
            if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                // 用户已把界面切到后台：这一级之后系统很可能就 destroy Activity 了。
                //
                // 当前会话 id 取进程级持有者 `ChatBridge.currentSessionId`（伴生对象里的
                // 可空字段）—— 它才是「用户此刻摆在哪个会话上」的真相，不能用页面侧那份。
                // 不传 keepSid：
                //  · 会话态那边由 `st.isBusy || st.streamJob != null` 自己保护正在跑的；
                //  · WebView 池那边由 SessionFragment.evictPoolUnderPressure 内部跳过自己的
                //    `currentSessionId`（实例字段，进程级代码够不到，也不该够到）。
                val evictedStates = com.mcp.SessionStateStore.evictIdleUnderPressure()
                val evictedViews = com.mcp.SessionFragment.evictPoolUnderPressure()
                com.mcp.LogStore.i(
                    "TRIM",
                    "内存压力让位 level=$level 淘汰会话态=$evictedStates WebView=$evictedViews",
                )
            }
            if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                // 系统真的快 OOM 了（RUNNING_CRITICAL / COMPLETE）：
                // 上一档只扔「闲置会话态」；这一档进一步放掉**非当前会话**的 openAIMessages
                // 缓冲（history 保留，下次发送时 ensureOpenAIContextSeeded 会重新读盘播种）。
                //
                // 为什么只放缓冲不扔 history：history 是本地消息树，重建要重读盘 + 重算
                // 分支，且很多调用点直接读它；缓冲是「发给模型的完整副本」，与 history
                // 是两份独立对象（长会话几十 MB），扔它代价最小、收益最大。
                val evictedBuffers = com.mcp.SessionStateStore.evictBuffersUnderPressure()
                com.mcp.LogStore.i("TRIM", "内存压力让位 level=$level 放掉缓冲=$evictedBuffers")
            }
        }.onFailure { android.util.Log.w("TRIM", "内存压力让位失败", it) }
    }

    /**
     * 系统内存真的见底时（onLowMemory，等价于 TRIM_MEMORY_COMPLETE 的旧口径）。
     *
     * onTrimMemory 在 Android 4.1+ 是主路径，但 onLowMemory 仍可能被调用（部分 ROM /
     * 低内存设备）。这里做与 TRIM_MEMORY_RUNNING_CRITICAL 同级的处置：放掉非当前会话的
     * openAIMessages 缓冲 + 淘汰闲置会话态 + 淘汰闲置 WebView。
     *
     * 不碰当前会话、不碰正在生成的流（与 onTrimMemory 同一条铁律）。
     */
    override fun onLowMemory() {
        super.onLowMemory()
        runCatching {
            com.mcp.LogStore.trimTo(40)
            val evictedBuffers = com.mcp.SessionStateStore.evictBuffersUnderPressure()
            val evictedStates = com.mcp.SessionStateStore.evictIdleUnderPressure()
            val evictedViews = com.mcp.SessionFragment.evictPoolUnderPressure()
            com.mcp.LogStore.i(
                "TRIM",
                "onLowMemory 让位 放掉缓冲=$evictedBuffers 淘汰会话态=$evictedStates WebView=$evictedViews",
            )
        }.onFailure { android.util.Log.w("TRIM", "onLowMemory 让位失败", it) }
    }

    override fun onTerminate() {
        // 只兜底「进程真的要死了」这一刻，且只杀本 App fork 出去的进程。
        // ⚠️ 绝不能挂到 Activity.onDestroy / 返回键 / 划后台：那些只是切界面或重载，
        // 一旦误杀，用户正在跑的长任务、常驻 shell、会话状态会被连带清掉。
        runCatching { com.mcp.ptc.PersistentShellRegistry.resetAll() }
        runCatching { com.mcp.BashTaskManager.killAllForAppExit(this) }
        super.onTerminate()
    }

    companion object {
        /**
         * 进程级 Application 引用（onCreate 里赋值）。
         *
         * 给没有 Context 参数的 object（如 OpenClawWeChat.wxFileLog）落文件日志用。
         * 只放 applicationContext 级的东西，不持有 Activity（否则泄漏）。
         */
        @Volatile
        var appContext: Context? = null
            private set

        /** 读偏好并应用日夜模式；启动与设置页切换共用同一份映射。 */
        fun applySavedNightMode(ctx: Context) {
            val theme = ctx.getSharedPreferences(MainActivity.PREF_TAB_MODE, Context.MODE_PRIVATE)
                .getString(MainActivity.PREF_THEME, MainActivity.THEME_SYSTEM) ?: MainActivity.THEME_SYSTEM
            applyNightMode(theme)
        }

        /** 主题偏好 → AppCompatDelegate 模式。 */
        fun applyNightMode(theme: String) {
            val mode = when (theme) {
                MainActivity.THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                MainActivity.THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
            // 同值不重复设置：重复设置本身也会触发无谓的重建。
            if (AppCompatDelegate.getDefaultNightMode() != mode) {
                AppCompatDelegate.setDefaultNightMode(mode)
            }
        }
    }
}
