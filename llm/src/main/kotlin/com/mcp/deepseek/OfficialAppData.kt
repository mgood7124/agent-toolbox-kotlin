package com.mcp.deepseek

import com.mcp.LogStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 读取官方 DeepSeek App（com.deepseek.chat）私有目录里的设备指纹。
 *
 * 为什么需要：登录 body 里的 device_id 是数美 SDK（SmAntiFraud.getDeviceId）产出的
 * 89 字符密文，本地算法无法复现。但官方 App 把该值明文存在自己的 SharedPreferences
 * 里（root 可读），所以 root 设备无需抓包即可直接取用。
 *
 * 实证（本机 com.deepseek.chat 2.5.2）：
 *   - 数美 device_id 存于 shared_prefs 下某个 xml，长度 88 字符；而登录实际提交的是
 *     89 字符，恰好等于「前缀 B + 该值」，故读取后需补 B。
 *   - x-rangers-id 取自 applog_stats 系列的 bd_did（如 7686999416883922188）。
 *
 * 所有读取都经 su，未 root / 未授权 / 官方 App 未装时静默返回空串，由调用方回退。
 */
object OfficialAppData {

    private const val PREFS_DIR = "/data/data/com.deepseek.chat/shared_prefs"

    /** 一次性 dump 全部 prefs（约 10KB），在 Kotlin 侧解析，避免多次 fork su。 */
    private const val CAT_ALL_PREFS = "cat " + PREFS_DIR + "/*.xml"

    private val latch = CountDownLatch(1)
    private val started = AtomicBoolean(false)

    @Volatile private var cachedSmDeviceId: String = ""
    @Volatile private var cachedRangersId: String = ""

    /** 后台预热（幂等）。由 AuthPrefs 构造时调用，避免首次登录才阻塞读 su。 */
    fun preloadAsync() {
        if (!started.compareAndSet(false, true)) return
        val t = Thread(Runnable { load() }, "official-app-data")
        t.isDaemon = true
        t.start()
    }

    /** 等待预热完成，最多 timeoutMs 毫秒；超时按「读不到」处理。 */
    fun awaitLoaded(timeoutMs: Long) {
        if (!started.get()) preloadAsync()
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** 官方 App 的数美 device_id（89 字符）；未读到返回空串。 */
    fun smDeviceId(): String {
        if (!started.get()) preloadAsync()
        return cachedSmDeviceId
    }

    /** 官方 App 的 x-rangers-id（bd_did）；未读到返回空串。 */
    fun officialRangersId(): String {
        if (!started.get()) preloadAsync()
        return cachedRangersId
    }

    private fun load() {
        try {
            val dump = suCat(CAT_ALL_PREFS)
            if (dump.isNullOrEmpty()) {
                LogStore.i("DEVICE", "未读到官方 App 数据（未 root / 未授权 / 官方 App 未装）")
            } else {
                cachedSmDeviceId = normalizeSmId(findSmRaw(dump))
                cachedRangersId = findBdDid(dump)
                if (cachedSmDeviceId.isNotEmpty()) {
                    LogStore.i("DEVICE", "读到官方数美 device_id（" + cachedSmDeviceId.length + " 字符）")
                } else {
                    LogStore.i("DEVICE", "未找到官方 device_id，将回退本地算法")
                }
                if (cachedRangersId.isNotEmpty()) {
                    LogStore.i("DEVICE", "读到官方 x-rangers-id：" + cachedRangersId)
                }
            }
        } catch (e: Exception) {
            LogStore.e("DEVICE", "读取官方 App 数据失败：" + (e.message ?: e.toString()))
        } finally {
            latch.countDown()
        }
    }

    /**
     * 归一化为登录可用的 89 字符值。
     * 实证：SharedPreferences 里存 88 字符，提交值是它前面补一个 B。
     */
    private fun normalizeSmId(raw: String): String {
        if (raw.isEmpty()) return ""
        return if (raw.length == 88) "B" + raw else raw
    }

    /**
     * 在全部 prefs 文本里找长度 84..92 且全为 base64 字符的 string 值（多个取最长）。
     *
     * 必须从 `<string` 开始定位：若只找 `>`，第一轮会命中 XML 声明 `<?xml ... ?>` 的收尾
     * 尖括号，其到首个 `</string>` 的跨度把真正的值一并吞掉，后续 idx 越过该值，永远读不到。
     */
    private fun findSmRaw(xml: String): String {
        var best = ""
        var idx = 0
        val open = "<string"
        val close = "</string>"
        while (true) {
            val st = xml.indexOf(open, idx)
            if (st < 0) break
            val s = xml.indexOf(">", st)
            if (s < 0) break
            val e = xml.indexOf(close, s)
            if (e < 0) break
            val v = xml.substring(s + 1, e).trim()
            if (v.length in 84..92 && v.length > best.length && isBase64(v)) best = v
            idx = e + 1
        }
        return best
    }

    private fun isBase64(s: String): Boolean {
        for (c in s) {
            val ok = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == 43.toChar() || c == 47.toChar() || c == 61.toChar()
            if (!ok) return false
        }
        return true
    }

    /** 取 name="bd_did" 的值（19 位数字）。 */
    private fun findBdDid(xml: String): String {
        val key = "name=" + 34.toChar() + "bd_did" + 34.toChar() + ">"
        val s = xml.indexOf(key)
        if (s < 0) return ""
        val e = xml.indexOf("<", s + key.length)
        if (e < 0) return ""
        return xml.substring(s + key.length, e).trim()
    }

    /**
     * 执行 su 读 prefs 并返回 stdout；失败/超时/非 0 退出返回 null。
     *
     * **必须带 -M（mount-master）**：Android 10+ 每个应用有独立的 mount namespace，
     * 里面其他应用的 /data/data/<pkg> 被 bind-mount 遮蔽（只有自己那份可见）。
     * app 进程直接 su -c 时 su 继承的是 app 的 namespace，看不到 com.deepseek.chat 的目录；
     * `su -M` 会切到 init 的全局 namespace，才能读到。
     *
     * 先试 -M（KernelSU/Magisk 均支持）；部分旧版 su 不认该参数会立刻退出，
     * 此时回退无 -M 的调用（在 Android 9 及更早、或已关闭 namespace 隔离的环境下仍可用）。
     */
    private fun suCat(script: String): String? {
        return suExec(listOf("su", "-M", "-c", script)) ?: suExec(listOf("su", "-c", script))
    }

    /** 启动一次 su 调用，8 秒看门狗兜底；成功返回 stdout，否则 null。 */
    private fun suExec(cmd: List<String>): String? = try {
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val watchdog = Thread(Runnable {
            try { Thread.sleep(8000) } catch (e: InterruptedException) { return@Runnable }
            runCatching { p.destroy() }
        }, "su-watchdog")
        watchdog.isDaemon = true
        watchdog.start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        val code = p.waitFor()
        watchdog.interrupt()
        if (code == 0 && out.isNotBlank()) out else null
    } catch (e: Exception) {
        null
    }
}
