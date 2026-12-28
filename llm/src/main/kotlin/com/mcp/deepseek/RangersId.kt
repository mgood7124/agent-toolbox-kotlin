package com.mcp.deepseek

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

/**
 * Rangers 设备标识（请求头 `x-rangers-id`）。
 *
 * **口径（DeepSeek Android 2.7.5，proxypin_export_2026-11-10.har 完整聊天流）**：
 * 官方每个 API 请求都带 19 位数字 bd_did（如 `7687682698936063242`）。
 * 取值优先级：官方 App prefs 里的 bd_did（[OfficialAppData.officialRangersId]，与官方
 * 同设备标识）→ 本地生成并持久化的 19 位数字。11-09 抓包后段出现的「空串 x-rangers-id」
 * 属该设备当时的异常态（设备信息未就绪），不作为常态口径。
 *
 * 历史约束（仍适用）：该值必须跨冷启动稳定——每次重启换一个 ID 比缺失更危险
 * （同一账号反复从「新设备」出现是最强风控信号），故持久化到 SharedPreferences。
 *
 * 与 [DeviceIdGenerator.generate] 无关：后者产出的是 x-device-id / 登录 body 的 device_id
 * （android_id + "_" + BRAND 的 AES-128-CBC 密文），与本类不是同一物。
 */
object RangersId {

    @Volatile private var sp: SharedPreferences? = null
    @Volatile private var cached: String = randomId()
    @Volatile private var settled = false

    /**
     * 绑定持久化存储。幂等，重复调用以最后一次为准。
     * 由 [AuthPrefs] 构造函数调用，从而覆盖所有 DeepSeek 调用点（AuthPrefs 是所有
     * DeepSeek API 调用前取 token 的必经入口）。未调用时退化为进程内内存 ID。
     */
    @Synchronized
    fun init(context: Context) {
        val ctx = context.applicationContext
        val s = try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        } catch (e: Exception) {
            null
        }
        sp = s
        settle()
    }

    /** 取当前设备标识；首次调用时生成并持久化（若已 [init]）。 */
    @Synchronized
    fun get(): String {
        // 优先用官方 App 的 bd_did：与官方客户端保持同一设备标识，
        // 避免「同一账号反复以新设备出现」这一强风控信号。读不到才回退随机值。
        val official = OfficialAppData.officialRangersId()
        if (official.isNotEmpty()) return official
        settle()
        return cached
    }

    /** 收敛到最终值：优先用盘上已有 ID，否则落盘当前内存 ID。只执行一次。 */
    private fun settle() {
        if (settled) return
        val stored = sp?.getString(KEY_ID, null)
        if (!stored.isNullOrBlank()) {
            cached = stored
        } else {
            runCatching { sp?.edit()?.putString(KEY_ID, cached)?.apply() }
        }
        settled = true
    }

    /**
     * 生成 19 位数字 ID，对齐抓包实测形态（`7663993901304252166`）。
     * 取值区间 [1e18, 9e18] 内的 Long 恒为 19 位十进制数。
     */
    private fun randomId(): String {
        val r = SecureRandom()
        var v: Long
        do {
            v = r.nextLong()
        } while (v !in MIN..MAX)
        return v.toString()
    }

    private const val MIN = 1_000_000_000_000_000_000L
    private const val MAX = 9_000_000_000_000_000_000L
    private const val PREFS = "deepseek_device"
    private const val KEY_ID = "rangers_id"
}
