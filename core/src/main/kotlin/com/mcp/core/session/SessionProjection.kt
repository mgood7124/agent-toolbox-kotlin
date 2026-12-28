package com.mcp.core.session

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/**
 * 会话投影：一条从事件流派生出来的状态（照抄 deepseek-harness
 * `packages/session-projection`）。
 *
 * 投影不是缓存，是**唯一的状态来源**：inbox、catalog、descriptor 身份、计时，
 * 全部由同一条事件流折出来。落盘的是事件、派生的是投影——于是「续跑一个子 Agent」
 * 只需要重放事件，不存在第二份需要保持同步的状态。
 *
 * @param S 投影状态类型。
 */
interface SessionProjection<S : Any> {
    /** 投影键；在一个会话内唯一。 */
    val key: String

    /**
     * 状态格式版本。**只增不减**，且必须随不兼容的状态变更递增：
     * 读方遇到不认识的版本就该判定「这份投影我解释不了」，而不是按新语义硬解。
     */
    val stateVersion: Int

    /** 初始状态。[inheritedEventCount] 之前的 fork 种子事件**不计入**——见 [apply]。 */
    fun init(header: SessionHeader, inheritedEventCount: Long): S

    /** 应用一条事件；不关心的事件原样返回状态。 */
    fun apply(state: S, event: SessionEvent): S

    /** 该投影是否关心这条事件（折全量日志时的快速筛）。 */
    fun caresAbout(event: SessionEvent): Boolean = true

    /**
     * 类型擦除后的桥，供投影表遍历异构投影时调用。
     *
     * 整个移植里唯一一处与投影有关的 unchecked 转换，位置固定在这里。
     * 实现体不做任何别的���——调用方必须保证传入的 `state` 确实是本投影的 S。
     */
    @Suppress("UNCHECKED_CAST")
    fun applyErased(state: Any?, event: SessionEvent): Any? =
        if (state == null) null else apply(state as S, event)
}

/**
 * 投影表：把一组 [SessionProjection] 对一条事件流折成状态表。
 *
 * 泛型在这里被有意擦掉：投影种类随调用方而变，而 Kotlin 的泛型擦除让
 * 「按 key 取回强类型状态」只能靠一次 unchecked 转换。转换集中在
 * [stateOf] 一处，且要求调用方自己知道 key 对应哪个 S——这是本仓能接受的代价，
 * 换来的是不必给每个投影单开一个类型化注册 API。
 */
class SessionProjectionTable(
    private val projections: List<SessionProjection<*>> = emptyList(),
) {
    private val byKey = projections.associateBy { it.key }

    init {
        val dupes = projections.groupBy { it.key }.filterValues { it.size > 1 }.keys
        if (dupes.isNotEmpty()) {
            throw IllegalArgumentException("投影键重复注册: " + dupes.joinToString(", "))
        }
    }

    /** 折出一条事件流上的全部投影状态。[unregistered] 是没注册到的键。 */
    fun fold(
        header: SessionHeader,
        events: List<SessionEvent>,
        unregistered: MutableSet<String> = mutableSetOf(),
    ): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for (p in projections) {
            var s: Any? = p.init(header, header.inheritedEventCount)
            for (e in events) {
                // fork 继承来的事实不属于这个会话——不排除的话，父会话的子 Agent
                // 会以「我自己的孩子」的身份出现在列表里。
                if (e.seq < header.inheritedEventCount) continue
                if (!p.caresAbout(e)) continue
                s = p.applyErased(s, e)
            }
            out[p.key] = s
        }
        return out
    }

    fun has(key: String): Boolean = byKey.containsKey(key)

    /**
     * 取一个投影的强类型状态。
     *
     * @throws IllegalStateException 投影未注册——读方必须显式处理（AGENTS.md §1.4）。
     */
    @Suppress("UNCHECKED_CAST")
    fun <S : Any> stateOf(states: Map<String, Any?>, key: String): S {
        if (!byKey.containsKey(key)) {
            throw IllegalStateException("投影 '" + key + "' 未注册，无法读取它的状态")
        }
        if (!states.containsKey(key)) {
            throw IllegalStateException("投影 '" + key + "' 没有状态：该会话的观测里缺这条记录")
        }
        return states[key] as S
    }

    /** 便捷入口：直接折出某个投影的强类型状态。 */
    @Suppress("UNCHECKED_CAST")
    fun <S : Any> foldOne(p: SessionProjection<S>, header: SessionHeader, events: List<SessionEvent>): S {
        var s = p.init(header, header.inheritedEventCount)
        for (e in events) {
            if (e.seq < header.inheritedEventCount) continue
            if (!p.caresAbout(e)) continue
            s = p.apply(s, e)
        }
        return s
    }
}

/** 组装一条事件信封（测试与落盘共用）。 */
fun sessionEvent(
    type: String,
    seq: Long,
    time: Long = 0,
    data: JsonObject = JsonObject(emptyMap()),
    ignorable: Boolean = false,
    surfaceOp: String? = null,
): SessionEvent = SessionEvent(type, seq, time, data, ignorable, surfaceOp)
