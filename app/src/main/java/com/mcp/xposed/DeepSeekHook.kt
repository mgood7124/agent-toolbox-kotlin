package com.mcp.xposed

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.View
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Xposed 模块入口（`assets/xposed_init` 指向本类）。作用域只勾 `com.deepseek.chat`。
 *
 * 适配基线：官方 DeepSeek App **2.7.5 / versionCode 295**，业务类未混淆。
 * 模块进程里**只有三件事**：读屏（[ComposeTextReader]）、写输入框（[DeepSeekInputDriver]）、
 * 与主 App 的 [XposedBridgeProvider] 往返。协议解析、工具执行、结果格式化、
 * Agent 运行参数全部在主 App 的 [XposedChannelEngine]，不在这里复制一份。
 *
 * 关于 Android 11+ 包可见性：目标 App 不会声明 `queries` 指向 `com.mcp`，
 * 某些 ROM 上解析 exported provider 前会先查包信息，故 [installPackageVisibilityFallback]
 * 只针对 `com.mcp` 做一次最小放行；`ContentResolver.call` 本身按 authority 走 AMS，
 * 通常不受 queries 过滤，这个 hook 是兜底而非主路径。
 */
class DeepSeekHook : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != XposedChannelContract.TARGET_PACKAGE) return
        Log.i(TAG, "加载 Xposed 通道，目标 ${lpparam.packageName}")
        runCatching { installPackageVisibilityFallback(lpparam) }
            .onFailure { Log.w(TAG, "包可见性兜底未安装，继续走主路径", it) }
        runCatching { installInputActionLearning(lpparam) }
            .onFailure { Log.w(TAG, "发送动作学习未安装，退回 IME 发送", it) }
        runCatching { installModelFallback(lpparam) }
            .onFailure { Log.w(TAG, "消息模型兜底未安装，继续用语义树", it) }
        runCatching { installActivityHook(lpparam) }
            .onFailure { Log.e(TAG, "Activity hook 失败，通道不可用", it) }
        runCatching { installPanelGlow(lpparam) }
            .onFailure { Log.w(TAG, "发光面板绘制 hook 未安装", it) }
    }

    /**
     * 发光面板：hook `AndroidComposeView.dispatchDraw`，在官方 Compose 视图每帧
     * 画完之后把呼吸发光紫色描边直接叠画在同一块画布上（见 [DeepSeekInputDriver]
     * .drawPanelGlow）。这比自建覆盖层精确——坐标就是宿主画布真实坐标，
     * 且面板是 Compose 直绘、本来就没有对应的原生 View 可借。
     */
    private fun installPanelGlow(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cls = XposedHelpers.findClass(
            "androidx.compose.ui.platform.AndroidComposeView", lpparam.classLoader,
        )
        XposedBridge.hookAllMethods(cls, "dispatchDraw", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                // 进入本帧绘制：开始收集官方画的 drawRoundRect（面板背景就在其中）。
                DeepSeekInputDriver.beginCollect()
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val host = param.thisObject as? View ?: return
                val canvas = param.args?.firstOrNull() as? Canvas ?: return
                DeepSeekInputDriver.drawPanelGlow(host, canvas)
            }
        })
        // 绘制指令采集：**仅诊断，不是半径来源**（见 DeepSeekInputDriver.PANEL_CORNER_DP）。
        //
        // jadx 逆向 DeepSeek 2.7.5 已证实：面板背景是 Modifier.background(color, shape)
        // （da8.q → zi0），shape = 28dp 连续圆角（yz1.a = new y8a(28f)），Compose 转成
        // Outline 走 drawPath，**从不调用 Canvas.drawRoundRect**。所以「本帧 0 笔圆角
        // 矩形」是结构性事实，不是「静态帧重放显示列表」也不是「hook 没挂上」——此前
        // 这两个判断均被推翻。旧版缓存到的 82.5px(22dp) 是界面上其他圆角 View 的指令，
        // 被误当成面板半径。下面这几个 hook 保留只为快照核对，绘制不再消费其数据。
        val hookTargets = listOf(
            "android.graphics.BaseCanvas",
            "android.graphics.Canvas",
            "android.view.RecordingCanvas",   // API 29+
            "android.view.DisplayListCanvas", // API 21~28
        )
        var hookedAny = false
        for (name in hookTargets) {
            runCatching {
                val target = XposedHelpers.findClass(name, null) ?: return@runCatching
                XposedBridge.hookAllMethods(target, "drawRoundRect", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        DeepSeekInputDriver.noteRoundRect(
                            param.thisObject as? Canvas, param.args ?: return,
                        )
                    }
                })
                hookedAny = true
            }.onFailure { /* 该版本无此类，继续下一个候选 */ }
        }
        if (!hookedAny) Log.w(TAG, "drawRoundRect hook 未安装，圆角半径退回硬编码")
        // 面板背景几何主路：Compose `background(color, shape)` 在自定义 CornerBasedShape
        // 下走 Outline.Generic → drawPath（绝不走 drawRoundRect，旧版恒 0 笔已证实）。
        // 逐类 hook drawPath(Path, Paint)，每帧把 FILL 型圆角卡片路径交给
        // DeepSeekInputDriver.notePanelPath，再用 computeBounds 反推矩形——纯几何、
        // 与焦点/键盘/窗口 resize 无关，专门解决「未聚焦态 a11y 节点树不构建导致定位不到」。
        for (name in hookTargets) {
            runCatching {
                val target = XposedHelpers.findClass(name, null) ?: return@runCatching
                XposedBridge.hookAllMethods(target, "drawPath", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        DeepSeekInputDriver.notePanelPath(
                            param.thisObject as? Canvas,
                            param.args?.firstOrNull(),
                            param.args?.getOrNull(1) as? Paint,
                        )
                    }
                })
            }.onFailure { /* 该版本无此类，继续下一个候选 */ }
        }
        // 补充来源：Compose 若用 Outline 设置圆角背景（部分 shape/graphicsLayer 路径），
        // 会走 Outline.setRoundRect，与显示列表重放无关，命中即拿到真实半径。
        runCatching {
            XposedBridge.hookAllMethods(
                android.graphics.Outline::class.java, "setRoundRect",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        DeepSeekInputDriver.noteOutlineRadius(param.args ?: return)
                    }
                },
            )
        }.onFailure { /* 无 Outline API，忽略 */ }
    }

    /** 学习用户真实点击的发送动作，之后工具结果复用同一条链路发出。 */
    private fun installInputActionLearning(lpparam: XC_LoadPackage.LoadPackageParam) {
        val candidates = listOf(
            "com.deepseek.chat.ui.pages.chat.session.capabilities.ChatPageInputCapability",
            "com.deepseek.chat.ui.pages.chat.session.capabilities.ChatPageInputCapabilityImpl",
            "com.deepseek.chat.ui.pages.chat.session.capabilities.ChatPageInputCapabilityImplV2",
            "com.deepseek.chat.ui.pages.chat.session.ChatSessionComponent",
            "com.deepseek.chat.ui.pages.chat.session.ChatPageSessionComponent",
        )
        candidates.forEach { name ->
            val cls = runCatching { XposedHelpers.findClass(name, lpparam.classLoader) }.getOrNull()
                ?: return@forEach
            runCatching {
                XposedBridge.hookAllMethods(cls, "executeInputAction", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val action = param.args?.firstOrNull() ?: return
                        runCatching { DeepSeekInputDriver.learnInputAction(param.thisObject, action) }
                    }
                })
            }
        }
    }

    /** 消息模型兜底：hook Composable 入口，从 AppBaseMessage 反射取 content。 */
    private fun installModelFallback(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cls = runCatching {
            XposedHelpers.findClass(
                "com.deepseek.chat.ui.pages.chat.session.components.message_items.assistant" +
                    ".AssistantChatMessageContentKt",
                lpparam.classLoader,
            )
        }.getOrNull() ?: return
        runCatching {
            XposedBridge.hookAllMethods(cls, "AssistantChatMessageContent", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.args?.forEach { arg ->
                        if (arg == null) return@forEach
                        val n = arg.javaClass.name
                        if (!n.contains("AppBaseMessage") && !n.contains("ChatMessage")) return@forEach
                        val text = runCatching {
                            arg.javaClass.methods
                                .firstOrNull { it.name == "getContent" && it.parameterTypes.isEmpty() }
                                ?.invoke(arg)?.toString()
                        }.getOrNull()
                        if (!text.isNullOrBlank()) ComposeTextReader.ModelTextCache.append(text)
                    }
                }
            })
        }
    }

    private fun installPackageVisibilityFallback(lpparam: XC_LoadPackage.LoadPackageParam) {
        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.app.ApplicationPackageManager", lpparam.classLoader,
                "getApplicationInfo", String::class.java, Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.args?.firstOrNull() != "com.mcp") return
                        if (param.result == null || param.throwable != null) {
                            param.throwable = null
                            param.result = ApplicationInfo().apply { packageName = "com.mcp" }
                        }
                    }
                },
            )
        }
    }

    private fun installActivityHook(lpparam: XC_LoadPackage.LoadPackageParam) {
        XposedHelpers.findAndHookMethod(
            "android.app.Activity", lpparam.classLoader, "onResume",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    if (activity.javaClass.name != "com.deepseek.chat.MainActivity") return
                    ChannelLoop.attach(activity)
                }
            },
        )
    }

    private object ChannelLoop {
        @Volatile private var current: Loop? = null

        fun attach(activity: Activity) {
            val old = current
            if (old != null && old.activityRef.get() === activity) return
            old?.stop()
            current = Loop(activity).also { it.start() }
        }
    }

    /** 轮询循环：读屏在 UI 线程，跨进程 call 在 worker 线程，两者不互相阻塞。 */
    private class Loop(activity: Activity) {
        val activityRef = WeakReference(activity)
        private val app: Context = activity.applicationContext
        private val ui = Handler(Looper.getMainLooper())
        private val thread = HandlerThread("xposed-channel").apply { start() }
        private val worker = Handler(thread.looper)
        @Volatile private var running = true
        @Volatile private var lastInput = ""
        @Volatile private var pollMs = XposedChannelContract.DEFAULT_POLL_MS
        @Volatile private var channelEnabled = true
        // ACK 丢失会让引擎一直停在 WAITING_ACK。缓存「发送后那一帧」的文本重试，
        // 不用重试时刻的最新文本 —— 那时回复可能已开始流式，基线会吃掉回复开头。
        @Volatile private var pendingAckText: String? = null
        private val sessionId = "xposed-" + System.currentTimeMillis()

        fun start() {
            val hello = call(XposedChannelContract.METHOD_HELLO, Bundle())
            if (hello?.getString(XposedChannelContract.KEY_REASON) == "disabled") {
                pollMs = 5000L
                channelEnabled = false
            } else {
                pollMs = hello?.getLong(XposedChannelContract.KEY_POLL_MS, pollMs) ?: pollMs
                channelEnabled = true
                // 主 App 允许时用 root 启用「语义树增强」占位无障碍服务——否则新版
                // Compose 不构建语义树，读屏只能靠消息模型兜底、面板几何全靠估算。
                // 缺省视为允许（开关默认开）：只有主 App 显式下发 false 才跳过，
                // 避免旧版主 App / Bundle 传递丢 key 时静默失效（快照实证「未尝试」）。
                val boost = hello?.getBoolean(XposedChannelContract.KEY_SEMANTICS_BOOST, true) ?: true
                Log.i("XPOSED_SEMANTICS", "HELLO semantics_boost=$boost reason=${hello?.getString(XposedChannelContract.KEY_REASON)}")
                if (boost) {
                    SemanticsBoost.ensure(app)
                }
            }
            worker.post { tick() }
        }

        fun stop() {
            running = false
            thread.quitSafely()
        }

        private fun tick() {
            if (!running) return
            try {
                val a = activityRef.get() ?: return stop()
                if (a.isFinishing || a.isDestroyed) return stop()
                // 先补发上次没送达的 ACK，再继续本轮抓屏。
                pendingAckText?.let { if (sendAck(it)) pendingAckText = null }
                val screen = onUi { ComposeTextReader.read(a.window?.decorView) }.orEmpty()
                val input = onUi { DeepSeekInputDriver.readInput(a.window?.decorView) }.orEmpty()
                // 注入成功后把输入框面板改成呼吸发光紫色（覆盖层方案，通道禁用时隐藏）。
                if (channelEnabled) {
                    onUi { DeepSeekInputDriver.applyGlowBranding(a.window?.decorView) }
                    // 补偿：attach 对同一 Activity 只 start() 一次，若首次握手时通道
                    // 未启用（语义树增强被跳过），这里每轮补调（ensure 自身幂等）。
                    SemanticsBoost.ensure(app)
                } else onUi { DeepSeekInputDriver.clearGlowBranding() }
                // 输入框「有字 → 空」＝用户点了发送；模块自己写回的那次由引擎在
                // WAITING_ACK / WAITING_REPLY 阶段忽略 KEY_TASK，不会误当新任务。
                val task = if (lastInput.isNotBlank() && input.isBlank()) lastInput else null
                lastInput = input

                val extras = Bundle().apply {
                    putString(XposedChannelContract.KEY_SESSION_ID, sessionId)
                    putString(XposedChannelContract.KEY_TEXT, screen)
                    if (task != null) putString(XposedChannelContract.KEY_TASK, task)
                }
                // call 失败（主 App 未安装 / Provider 未就绪）时用空 Bundle 兜底，
                // 让循环继续而不是静默停摆；下面所有取值都基于这个非空 Bundle。
                val resp = call(XposedChannelContract.METHOD_SUBMIT, extras) ?: Bundle()
                when (resp.getString(XposedChannelContract.KEY_ACTION)) {
                    XposedChannelContract.ACTION_SEND -> {
                        val delay = resp.getLong(XposedChannelContract.KEY_DELAY_MS, 0L)
                        if (delay > 0) Thread.sleep(delay)
                        val payload = resp.getString(XposedChannelContract.KEY_PAYLOAD).orEmpty()
                        val sent = onUi { DeepSeekInputDriver.send(a.window?.decorView, payload) } ?: false
                        if (!sent) Log.w(TAG, "写入/发送未成功，等待下一轮")
                        Thread.sleep(400)
                        val ackText = onUi { ComposeTextReader.read(a.window?.decorView) }.orEmpty()
                        pendingAckText = if (sendAck(ackText)) null else ackText
                        // 自己发送造成的清空不算新任务。
                        lastInput = ""
                    }
                    XposedChannelContract.ACTION_WAIT ->
                        Thread.sleep(resp.getLong(XposedChannelContract.KEY_DELAY_MS, pollMs))
                    XposedChannelContract.ACTION_STOP ->
                        Log.i(TAG, "本轮结束: ${resp.getString(XposedChannelContract.KEY_REASON)}")
                    else -> Unit
                }
            } catch (e: Exception) {
                Log.w(TAG, "轮询异常: ${e.message}")
            }
            if (running) worker.postDelayed({ tick() }, pollMs)
        }

        /** @return ACK 是否送达；未送达时由 [tick] 用同一份文本重试。 */
        private fun sendAck(text: String): Boolean {
            val extras = Bundle().apply {
                putString(XposedChannelContract.KEY_SESSION_ID, sessionId)
                putString(XposedChannelContract.KEY_TEXT, text)
            }
            return call(XposedChannelContract.METHOD_ACK, extras) != null
        }

        private fun call(method: String, extras: Bundle): Bundle? = runCatching {
            app.contentResolver.call(Uri.parse(XposedChannelContract.CONTENT_URI), method, null, extras)
        }.onFailure { Log.w(TAG, "call($method) 失败: ${it.message}") }.getOrNull()

        /** UI 线程同步取值；读屏 / 写输入框都必须在主线程，跨进程 call 不在这里。 */
        private fun <T> onUi(block: () -> T): T? {
            var result: T? = null
            val latch = CountDownLatch(1)
            ui.post {
                try {
                    result = block()
                } catch (e: Exception) {
                    Log.w(TAG, "UI 操作失败", e)
                } finally {
                    latch.countDown()
                }
            }
            if (!latch.await(3, TimeUnit.SECONDS)) return null
            return result
        }
    }

    private companion object {
        const val TAG = "XPOSED_HOOK"
    }
}
