package com.mcp.xposed

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log

/**
 * 用 **root 一条 settings 命令**把「语义树增强」打开：启用主 App 里的
 * [SemanticsEnablerService]（无事件占位服务）。
 *
 * 原理：新版 Jetpack Compose 在系统里没有任何启用的无障碍服务时**不构建语义树**
 * （`SemanticsOwner.rootSemanticsNode` 恒为 null，快照实证 `ownerOk=1 rootOk=0`），
 * 语义树读屏、输入面板几何实测全部失效。系统「无障碍已启用」标志点亮后，
 * Compose 立即开始维护语义树，所有实测路径恢复可用。
 *
 * 为什么由 DeepSeek 进程侧执行：模块代码就跑在官方 App 进程里，HELLO 握手时
 * 调一次即可；需要用户在 Magisk/KernelSU 里给 `com.deepseek.chat` 授予一次
 * superuser。**失败不永久放弃**：第一次 su 弹窗时用户可能还没来得及授权，
 * 老实现 `tried=true` 后整进程不再重试，用户授了权也无效（快照实证 rootOk=0）。
 * 现在未成功时每 20s 重试一次（幂等：已在列表则判成功），成功即停。
 *
 * 关键细节：**不能覆盖用户已启用的无障碍服务**——先读当前
 * `enabled_accessibility_services`，追加本服务（冒号分隔）再写回。
 */
object SemanticsBoost {

    private const val TAG = "XPOSED_SEMANTICS"
    private const val SERVICE = "com.mcp/com.mcp.xposed.SemanticsEnablerService"
    private const val RETRY_MS = 20_000L

    /** 最近一次尝试的状态（快照诊断用）。ok=true 表示服务已在启用列表。 */
    @Volatile var status: String = "未尝试"
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var appRef: Context? = null

    /** 最近一次 su 执行失败的原始错误（IOException 消息 / 退出码），快照诊断用。 */
    @Volatile private var lastErr: String = ""

    /** 已开始尝试（只启动一次重试循环，tick 循环里重复调 ensure 也安全）。 */
    @Volatile private var started = false

    /** HELLO 或 tick 循环里调用；未成功则定时重试，成功即停。幂等。 */
    fun ensure(context: Context) {
        if (started) return
        started = true
        appRef = context.applicationContext
        attempt()
    }

    private fun attempt() {
        val ctx = appRef ?: return
        runCatching {
            val current = Settings.Secure.getString(
                ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
            if (!current.isNullOrBlank() && current.split(':').any {
                    it.equals(SERVICE, ignoreCase = true) || it.endsWith("/.xposed.SemanticsEnablerService")
                }
            ) {
                status = "已启用 services=$current"
                Log.i(TAG, "语义树增强服务已在无障碍启用列表，停止重试")
                return
            }
            val updated = if (current.isNullOrBlank()) SERVICE else "$current:$SERVICE"
            val rc1 = su("settings put secure enabled_accessibility_services \"$updated\"")
            val rc2 = su("settings put secure accessibility_enabled 1")
            // 回读验证：settings put rc=0 不代表写进去了（某些 ROM 静默吞写）。
            val verify = Settings.Secure.getString(
                ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            val enabledFlag = Settings.Secure.getString(
                ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED,
            ).orEmpty()
            val ok = verify.split(':').any {
                it.equals(SERVICE, ignoreCase = true) || it.endsWith("/.xposed.SemanticsEnablerService")
            } && enabledFlag == "1"
            status = if (ok) "已启用 services=$verify enabled=$enabledFlag"
            else "rc=$rc1/$rc2 verify=${verify.ifEmpty { "空" }} enabled=$enabledFlag err=$lastErr（未生效，${RETRY_MS / 1000}s 后重试；su 首次弹窗需在 Magisk 授权）"
            Log.i(TAG, "语义树增强: $status")
        }.onFailure {
            status = "异常: ${it.message}"
            Log.w(TAG, "语义树增强失败", it)
        }
        if (!status.startsWith("已启用")) {
            handler.postDelayed({ attempt() }, RETRY_MS)
        }
    }

    /** @return su 命令退出码；-1 表示执行失败。多路兜底 + stderr 记入 [status]。 */
    private fun su(cmd: String): Int = runCatching {
        lastErr = ""
        // 路 1：Magisk 标准用法 `su -c cmd`。
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
        p.waitFor()
        if (p.exitValue() == 0) return@runCatching 0
        // 路 2：交互式 su（KernelSU / 部分旧 Magisk 对 -c 支持差异），命令写 stdin。
        val p2 = Runtime.getRuntime().exec("su")
        p2.outputStream.use { it.write((cmd + "\nexit\n").toByteArray()) }
        p2.waitFor()
        if (p2.exitValue() == 0) return@runCatching 0
        lastErr = "su 退出码 ${p.exitValue()}/${p2.exitValue()}"
        -1
    }.onFailure {
        // exec 抛 IOException = 系统里根本没有可执行的 su（常见原因：Magisk 把
        // DeepSeek 加进了 denylist / 卸载了模块的 su 挂载）。
        lastErr = "${it.javaClass.simpleName}: ${it.message}"
    }.getOrDefault(-1)
}
