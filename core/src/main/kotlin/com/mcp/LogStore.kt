package com.mcp

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

/** 日志级别（用于着色与过滤）。 */
enum class LogLevel { DEBUG, INFO, WARN, ERROR }

/**
 * 一条日志。
 * @param id      全局自增唯一 id（用于稳定 diff）。
 * @param time    写入时的毫秒时间戳。
 * @param tag     来源标签，如 POW / SSE / AUTH / NET / ERROR。
 * @param level   级别。
 * @param message 原始文本（SSE 场景下为全量 delta）。
 */
data class LogEntry(
    val id: Long,
    val time: Long,
    val tag: String,
    val level: LogLevel,
    val message: String
)

/**
 * 全局日志总线（进程内单例）。
 *
 * 设计目标：app 任意线程、任意位置都能 `log(...)` 一条，调用不挂起（[tryEmit]）；
 * 日志页通过 [newFlow] 实时订阅新增、通过 [trimFlow] 同步头部裁剪。环形缓冲上限
 * [MAX] 防止长时间运行后内存无限增长。
 *
 * 环形缓冲**同时限条数与总量**（见 [MAX] / [MAX_TOTAL_CHARS] / [MAX_ENTRY_CHARS]）：
 * 只限条数是不够的 —— 单条 SSE 完整响应体动辄数 MB，1000 条能把 Java 堆撑爆，
 * 表现为 OOM 抛在毫不相干的地方（曾在 TodoFragment 的 delay 上炸过）。
 *
 * 典型用法：
 *  - 写：`LogStore.i("POW", "算力校验中 42%")`
 *  - 读（日志页）：`launch { LogStore.newFlow.collect { ... } }`
 */
object LogStore {

    /** 环形缓冲条数上限（= 日志页可见行上限），超出后丢弃最旧条目（并通知日志页裁掉头部）。 */
    const val MAX = 200

    /**
     * 环形缓冲**总字符数**上限：条数的第二道闸。
     *
     * 为什么必须要有：[MAX] 只限条数，而单条大小没有任何上限 —— 有两处会把**完整**响应体
     * 写进来（DeepSeekApi 的 `原始响应体(完整): $rawBody`、OpenClawWeChat 的
     * `sendmessage 原始响应: $body`），长对话一次可达数 MB。按 200 条 × 4KB 算仍有
     * 800KB 常驻，再叠加大消息就又把堆吃回来了。按字符总量裁剪则与单条大小无关。
     */
    private const val MAX_TOTAL_CHARS = 400_000

    /**
     * 单条消息字符上限：超出只保留头尾，中间标注省略。
     *
     * 头尾才是排障真正要看的部分（开头是请求、结尾是结果），中间的大段正文对定位问题
     * 几乎没有价值，却要占住几百 KB × N 条。截断在**写入时**做，避免大字符串先进来了
     * 再判断 —— 那一下的瞬时分配本身就能触发 GC 抖动。
     */
    private const val MAX_ENTRY_CHARS = 4_000

    private val seq = AtomicLong(0)
    private val buffer = ArrayDeque<LogEntry>(MAX + 1)

    // extraBufferCapacity 让慢消费者（如未打开的日志页）不反向阻塞写方 tryEmit
    private val _new = MutableSharedFlow<LogEntry>(extraBufferCapacity = 1024)

    /**
     * 累计被裁掉的条目数（单调递增）。
     *
     * 为什么是 StateFlow 而不是 SharedFlow<Int> 事件：
     * 旧实现 `MutableSharedFlow<Int>(extraBufferCapacity = 16)` 用 tryEmit 发「本轮裁了几条」，
     * 容量满了 tryEmit **静默失败**（返回 false，没人重试）。高频日志下 trim 事件频繁，
     * 丢一次日志页就永久多出那几条 —— 缓冲只有 200，页面却能涨到它自己的 1000 上限，
     * 表现为「限制了 200 条却无限增长」。
     *
     * StateFlow 天然 conflate：订阅者只看到**最新累计值**，丢事件不丢状态。
     * 日志页记一个 lastSeenTrimmed，每次变化就按差值移除头部 —— 无论中间丢了多少次通知，
     * 最终状态永远与缓冲一致。
     */
    private val _trimmedTotal = MutableStateFlow(0L)

    /** 实时新增的日志条目流（replay=0，仅订阅后可见）。 */
    val newFlow: SharedFlow<LogEntry> = _new.asSharedFlow()

    /** 缓冲累计被裁剪掉的条目数（日志页据此把 items 头部裁到与缓冲一致）。 */
    val trimmedTotal: StateFlow<Long> = _trimmedTotal.asStateFlow()

    /** 当前缓冲的完整快照（供日志页首次打开时回灌历史）。 */
    fun snapshot(): List<LogEntry> = synchronized(buffer) { ArrayList(buffer) }

    /**
     * 同时写一份到 logcat。
     *
     * 为什么必须有这条旁路：本对象是**进程内**环形缓冲，进程一死就没了，
     * 而真机排障恰恰发生在「重启之后 / 崩溃之后 / 界面看不到的时候」。
     * 没有它，「子 Agent 干完了但没有回报」这类**无异常、纯时序**的故障
     * 在现场只能靠猜——连一条日志都留不下来。
     *
     * runCatching 是必须的：:core 的单测跑在 JVM 上，android.util.Log 是桩实现会抛
     * RuntimeException("not mocked")，不加这层包装整套单测直接红。
     */
    private fun mirrorToLogcat(tag: String, level: LogLevel, message: String) {
        runCatching {
            val line = truncate(message, LOGCAT_MAX_CHARS).replace('\n', ' ')
            val t = "DSH/" + tag
            when (level) {
                LogLevel.DEBUG -> android.util.Log.d(t, line)
                LogLevel.INFO -> android.util.Log.i(t, line)
                LogLevel.WARN -> android.util.Log.w(t, line)
                LogLevel.ERROR -> android.util.Log.e(t, line)
            }
        }
    }

    /** logcat 单条上限比页内缓冲小得多（4KB 页内 / 1KB 系统），超了系统会截断。 */
    private const val LOGCAT_MAX_CHARS = 900

    /** 写入一条日志（线程安全，任意线程可调用，不挂起）。 */
    fun log(tag: String, level: LogLevel, message: String) {
        mirrorToLogcat(tag, level, message)
        val e = LogEntry(seq.incrementAndGet(), System.currentTimeMillis(), tag, level, truncate(message))
        var trimmed = 0
        synchronized(buffer) {
            buffer.add(e)
            while (buffer.size > MAX || totalChars() > MAX_TOTAL_CHARS) {
                // 两个条件都要查：条数与字符总量任一超限就丢最旧，
                // 只判条数的话「大消息少而新」的窗口期里总量仍能飙上去。
                if (buffer.isEmpty()) break
                buffer.removeFirst()  // ArrayDeque O(1) 头部删除
                trimmed++
            }
        }
        _new.tryEmit(e)
        // 累计值而非事件：tryEmit 满了会静默丢，但累计值不会 —— 后到的订阅者
        // 照样能算出「总共该裁掉多少」，日志页与缓冲因此永远收敛到同一长度。
        if (trimmed > 0) _trimmedTotal.update { it + trimmed }
    }

    /**
     * 内存压力下把缓冲裁到 [keep] 条（系统发 onTrimMemory 时调用）。
     *
     * 平时上限 200 条，但「本进程 890MB、系统仅剩 755MB」的现场里，
     * 这 200 条 × 最多 4K 字符仍是几百 KB 常驻 —— 压力下该让位给活的东西。
     *
     * 只裁缓冲、不动 logcat 旁路：真机排障仍能在 logcat 里看到最近日志。
     * 裁完把累计值推进，日志页据此把 items 头部一起裁掉，两边长度保持收敛。
     */
    fun trimTo(keep: Int) {
        val target = keep.coerceAtLeast(0)
        var trimmed = 0
        synchronized(buffer) {
            while (buffer.size > target) {
                if (buffer.isEmpty()) break
                buffer.removeFirst()
                trimmed++
            }
        }
        if (trimmed > 0) _trimmedTotal.update { it + trimmed }
    }

    fun d(tag: String, msg: String) = log(tag, LogLevel.DEBUG, msg)
    fun i(tag: String, msg: String) = log(tag, LogLevel.INFO, msg)
    fun w(tag: String, msg: String) = log(tag, LogLevel.WARN, msg)
    fun e(tag: String, msg: String) = log(tag, LogLevel.ERROR, msg)

    /** 超长消息截断：保留头尾（排障真正需要的部分），中间标注省略了多少字符。 */
    private fun truncate(message: String, limit: Int = MAX_ENTRY_CHARS): String {
        if (message.length <= limit) return message
        val half = limit / 2
        val omitted = message.length - limit
        return message.take(half) +
            "\n…（已省略 $omitted 字符）…\n" +
            message.takeLast(half)
    }

    /** 缓冲内所有消息的字符总数（调用方须持buffer 锁）。 */
    private fun totalChars(): Int {
        var n = 0
        for (e in buffer) n += e.message.length
        return n
    }

    /** 清空缓冲（同时清空内存与流的历史，日志页应同步清空 UI）。 */
    fun clear() = synchronized(buffer) { buffer.clear() }
}
