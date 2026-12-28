package com.mcp.team

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 这个文件是谁改的：最近若干分钟内 agent 写盘的归属表。
 *
 * ## 为什么必须记
 *
 * 文件变动监视（[com.mcp.CodeWatch]）原先只看「目录里有东西变了」，然后去团队会话池里
 * 挑一条叫醒。于是开好几个团队时，改动和被叫醒的会话毫无关系：A 会话的队友改了 A 的代码，
 * 醒来的是 B。用户视角就是「我改的是这个项目，动的却是那个会话」。
 *
 * 另一种更难看的：改动其实是子 Agent 刚写的，而子会话永远进不了唤醒候选池，
 * 于是这条改动要么叫醒一个毫不相干的主会话，要么谁都不叫。
 *
 * 所以每次写盘都把「哪个会话做的」记下来，让监视器按归属投递：
 * 子 Agent 写的叫醒它自己的父会话，主会话写的只叫它自己，
 * 谁都不是（你在外部编辑器里改的）就老实说来源未知，不再随机挑一条。
 *
 * ## 为什么两侧都要走 [normalize]
 *
 * 写盘侧拿到的是绝对路径，扫描侧拿到的是相对监视根的路径。各写一套归一的结果是
 * 记录侧记成 A、查询侧查成 B，于是「明明记了归属却查不到」，最后又退回随机挑会话。
 *
 * ## 为什么不做「过期即失效」
 *
 * 曾经这里有一条 10 分钟的 TTL，理由是「太老的写盘当理由叫醒人只是噪音」。
 * 那个判断是错的：超时的归属不是噪音，而是**更该看的信号**——十分钟前写过、
 * 之后一直没人管，恰恰说明这条改动还没被处理。丢掉它等于把「还没人看的改动」
 * 变成「来源未知」，然后随机叫醒一条不相干的会话。
 *
 * 所以现在只保留「多久之前写的」这个事实，由调用方决定措辞；表本身靠**条数上限**
 * 防无限增长，而不是靠时间把证据删掉。
 */
object FileChangeAttribution {

    /** 上限：超出按最旧淘汰。一次会话跑一晚上可能写上千个文件，全留就是内存泄漏。 */
    private const val MAX_ENTRIES = 512

    /** 一条归属：谁、什么时候。 */
    data class Who(val sessionId: String, val at: Long)

    private val recent = ConcurrentHashMap<String, Who>()

    /**
     * 路径归一：优先 canonicalPath（消掉 .. 与重复分隔符），失败退化 absolutePath。
     *
     * 写盘侧与扫描侧必须调同一个函数，否则比对不成立。
     */
    fun normalize(path: String): String? {
        val p = path.trim()
        if (p.isEmpty()) return null
        return runCatching { File(p).canonicalPath }.getOrElse { File(p).absolutePath }
    }

    /**
     * 记一次写盘归属。
     *
     * 取执行期会话上下文（[com.mcp.ptc.currentSessionId]）：子 Agent 的工具跑在自己的
     * SessionElement 下，所以这里天然记成子会话 id —— 正是「子会话的改动要去找它的父」需要的。
     * 拿不到上下文就不记：宁可没有归属，也不要编一个出来。
     */
    fun record(absPath: String) {
        val sid = com.mcp.ptc.currentSessionId()?.takeIf { it.isNotBlank() } ?: return
        val key = normalize(absPath) ?: return
        val now = System.currentTimeMillis()
        recent[key] = Who(sid, now)
        if (recent.size > MAX_ENTRIES) evict(now)
    }

    /**
     * 查某绝对路径最近一次写入的归属。
     *
     * @param maxAgeMs 只认这么久以内的写入；null = 不限（默认）。
     *   默认不限是刻意的：老归属不是噪音，而是「写了还没人管」的证据。
     *   要限制的话由调用方显式传，并且它的措辞里必须如实说出「多久之前」。
     * @return 命中的归属；查不到返回 null。**过期不再返回 null** —— 见上面的说明。
     */
    fun lookup(absPath: String, maxAgeMs: Long? = null, now: Long = System.currentTimeMillis()): Who? {
        val key = normalize(absPath) ?: return null
        val who = recent[key] ?: return null
        if (maxAgeMs != null && now - who.at > maxAgeMs) return null
        return who
    }

    /** 只要会话 id 的便捷版本。 */
    fun lookupSession(absPath: String, now: Long = System.currentTimeMillis()): String? =
        lookup(absPath, null, now)?.sessionId

    /** 这条路径的写入时刻（毫秒）；没记过返回 null。正文里要说「多久之前」时用。 */
    fun lastWriteAt(absPath: String): Long? = lookup(absPath)?.at

    /** 当前表大小（测试与观测用）。 */
    fun size(): Int = recent.size

    /** 清空（测试用）。 */
    fun clear() {
        recent.clear()
    }

    private fun evict(now: Long) {
        if (recent.size <= MAX_ENTRIES) return
        val overflow = recent.size - MAX_ENTRIES
        recent.entries.sortedBy { it.value.at }.take(overflow).forEach { recent.remove(it.key) }
    }
}
