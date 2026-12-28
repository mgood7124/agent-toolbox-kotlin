package com.mcp.core.subagent

import kotlinx.coroutines.CompletableDeferred

/**
 * 激活态的容量池（照抄 deepseek-harness
 * packages/subagent/subagent/src/activation.ts 的 ActivationPool）。
 *
 * 池是**每棵激活树一棵**：根父会话自己**不占槽**，它的所有后代共享它。
 * 于是「父会话等一个孙 Agent」不会去等一个正被自己占着的槽位。
 *
 * **本仓扩展**：上游只有 reserve()（满即抛 ACTIVATION_LIMIT_REACHED），
 * 我们另给 tryReserve 供管理器排队使用。理由：agent_workflow 按层全量并发，
 * 同层节点数超过上限时，后面的节点**本可以等前面的跑完**——
 * 直接判失败是错的（实测 5 步工作流里第 5 步必挂）。
 */
class ActivationPool(private val capacity: Int) {

    private val slots = HashSet<Any>()

    /** 当前占用的槽位数（观测用）。 */
    val inUse: Int get() = synchronized(slots) { slots.size }

    /**
     * 占一个槽；满了直接抛错（照抄上游语义）。
     *
     * @return 归还函数（幂等）
     */
    fun reserve(): () -> Unit {
        val token = Any()
        val ok = synchronized(slots) {
            if (slots.size >= capacity) false else { slots.add(token); true }
        }
        if (!ok) {
            throw SubagentError(
                "子 Agent 并发已满（上限 " + capacity + "）：等一个已有的子 Agent 结束，" +
                    "或直接用现有的 Agent 把这件事做完。",
                SubagentError.ACTIVATION_LIMIT_REACHED,
            )
        }
        return release(token)
    }

    /**
     * 试占一个槽；满了返回 null 而**不抛错**（本仓扩展，给排队路径用）。
     *
     * @return 归还函数，或 null 表示当前没有空位
     */
    fun tryReserve(): (() -> Unit)? {
        val token = Any()
        val ok = synchronized(slots) {
            if (slots.size >= capacity) false else { slots.add(token); true }
        }
        return if (ok) release(token) else null
    }

    private fun release(token: Any): () -> Unit {
        val released = booleanArrayOf(false)
        return {
            // 幂等：重复归还会让计数变负，而计数变负会让池永远发不出槽位。
            if (!released[0]) {
                released[0] = true
                synchronized(slots) { slots.remove(token) }
            }
        }
    }
}

/**
 * 每个子 Agent 的串行锁（照抄上游 ChildLock）。
 *
 * 同一条链上吸收拒绝很关键：一次失败的关键段若把拒绝顺着链条传下去，
 * 会把一个**毫不相干**的后续调用也一起拒掉。
 */
class ChildLock {
    private val tails = HashMap<String, CompletableDeferred<Unit>>()

    /**
     * 取得当前子 Agent 的串行令牌；用完调 [LockHandle.close] 归还。
     *
     * 拿到令牌之前要 await() 前驱（如果有）。
     */
    fun enter(childId: String): LockHandle {
        val previous = synchronized(tails) { tails[childId] }
        val done = CompletableDeferred<Unit>()
        synchronized(tails) { tails[childId] = done }
        return LockHandle(previous, done) {
            synchronized(tails) {
                if (tails[childId] === done) tails.remove(childId)
            }
        }
    }

    class LockHandle internal constructor(
        /** 前驱令牌；null = 无前驱。 */
        val previous: CompletableDeferred<Unit>?,
        /** 本次进入的「全部前驱都结束」信号。 */
        val done: CompletableDeferred<Unit>,
        private val onClose: () -> Unit,
    ) {
        private var closed = false

        /** 归还令牌。重复调用安全。 */
        fun close() {
            if (closed) return
            closed = true
            done.complete(Unit)
            onClose()
        }
    }
}

/**
 * 本地失败记账（照抄上游 observeLocalFailure）。
 *
 * **先记的失败会赢过后来的取消**：停掉一个已经失败的子 Agent，
 * 不会把它的失败改写成取消。搞反了的话，模型收到的结论会与真实经过相反。
 */
class LocalFailureLog {
    private var failureAt: Long? = null

    /** 当前记下的失败位置；null = 没有未结的失败。 */
    val failure: Long? get() = failureAt

    fun recordFailure(seq: Long) {
        if (failureAt == null) failureAt = seq
    }

    /** 只有**更晚的**已提交 turn/end 能清掉失败。 */
    fun observeTurnEnd(seq: Long) {
        val at = failureAt
        if (at != null && seq > at) failureAt = null
    }
}

/**
 * 激活态的资源形态（照抄上游 ActivationResource）。
 *
 * LOCAL 持有本地 Agent、inbox、句柄；EXTERNAL 只有一次外部执行，
 * **不接受后续消息**（再发一律 NOT_CONTINUABLE）。
 */
sealed interface ActivationResource {
    data class Local(
        val childSessionId: String,
        /**
         * 本地执行句柄（照抄上游 Activation 上的 `handle`）。
         *
         * **它住在激活态里，不是另开一张查询表**：上游的每一处判定
         * （结算、中断、投递、捕获终态）都直接拿 `activation.handle.agent`，
         * 我们先前把它挪进一个可选的 lookup，于是 lookup 没人绑定时
         * 结算得到空结果、中断静默失效、send_message 直接报错——
         * 而句柄明明就在手上。
         */
        val handle: SubagentAgentHandle,
        /** 本次激活开始的输出边界（用于截取本 epoch 的事件后缀）。 */
        val outputStart: Long,
        /** 组合快照，供执行期闸门使用。 */
        val composition: SubagentComposition? = null,
    ) : ActivationResource

    data class External(val run: SubagentRun) : ActivationResource
}

/**
 * 子 Agent 的组合（对应上游的 ChildComposition：人格 / 工具过滤）。
 *
 * ⚠️ 原本这里还有本仓自加的 agentType 字段（EXPLORE / EDIT / … 那套 AgentType 名）。
 * 它已随 AgentType 定义层一起下线：子 Agent 不再有预先定义的角色，冷恢复时也就没有
 * 「人格 / 白名单 / 天花板」要重新施加。
 *
 * persona / toolFilter 两个上游槽位保留不动（AGENTS.md §4.12：本模块是上游接缝的移植，
 * 表面不自行裁剪）；本仓当前不写它们，于是恒为 null。
 */
data class SubagentComposition(
    /** 人格提示词。 */
    val persona: String? = null,
    /** 工具范围。 */
    val toolFilter: SubagentToolFilter? = null,
)

/** 激活态的结算准备度子机（照抄上游 SettlementState）。 */
enum class SettlementState { CLOSED, RETRY, WAIT, READY }

/**
 * 判定一个激活态是否已经可以结算（照抄上游 settlementState）。
 *
 * RETRY 是并发下的关键：观测在判定期间被 poke 过（收件箱变了、有子 Agent 结算），
 * 就得重来一轮——**顺序错了会把「还有活没干」判成「干完了」**。
 *
 * @param closing 是否已进入关闭事务
 * @param poked 本次判定用的观测是否已经被新的 poke 顶掉
 * @param ownedChildren 仍活着的直属子 Agent 数
 * @param hasPendingInbox 收件箱里还有未被认领的输入
 * @param hasUnresolvedFailure 是否记着尚未被更晚的 turn/end 覆盖的失败
 */
fun settlementState(
    closing: Boolean,
    poked: Boolean,
    ownedChildren: Int,
    hasPendingInbox: Boolean,
    hasUnresolvedFailure: Boolean,
): SettlementState = when {
    closing -> SettlementState.CLOSED
    poked -> SettlementState.RETRY
    ownedChildren > 0 -> SettlementState.WAIT
    !hasUnresolvedFailure && hasPendingInbox -> SettlementState.WAIT
    else -> SettlementState.READY
}

/**
 * 逐监听者隔离：抛异常的那个不影响其余。
 *
 * @param onListenerError 报告用；由调用方接日志（:core 不认识 Android 的 LogStore）。
 */
class ContainedListener<T>(
    private val label: String,
    private val body: (T) -> Unit,
    private val onListenerError: (String) -> Unit = {},
) {
    fun offer(value: T) {
        try {
            body(value)
        } catch (e: Throwable) {
            // 一个监听者崩了不能连累其余，更不能影响子 Agent 自身的结算。
            onListenerError(label + " 监听者抛异常（已忽略）: " + renderThrown(e))
        }
    }
}

/** 上游 renderThrown：连抛出的值本身都可能无法字符串化。 */
fun renderThrown(value: Throwable): String = try {
    value::class.java.simpleName + ": " + value.message
} catch (_: Throwable) {
    "<无法渲染的异常>"
}
