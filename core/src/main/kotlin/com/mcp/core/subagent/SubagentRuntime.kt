package com.mcp.core.subagent

import kotlinx.serialization.json.JsonObject

/**
 * 子 Agent 运行时服务（照抄 deepseek-harness
 * packages/subagent/subagent/src/index.ts）。
 *
 * 与上游的差别只有一处：Cordis 的服务容器换成显式构造器（见溯源表 §6）。
 * **所有检查与分流都在这一层，且都在任何子 Agent 被创建之前完成**——
 * 先接受再忽略，等于让模型拿到一个「参数写了但没生效」的结果，
 * 而失败原因会被归因到别处。
 */
class SubagentRuntime(
    private val manager: SubagentManager,
    /** 每个后端支持的能力位（照抄上游 `assertCapabilities`）。 */
    private val maxActive: Int = 8,
    private val onWarn: (String) -> Unit = {},
) {

    private val providers = LinkedHashMap<String, SubagentProvider>()

    /**
     * 注册一条后端通道。
     *
     * 「能不能跑」的判据是结构性的：本地后端实现 [LocalSubagentProvider]，
     * 其余走外部的 `start()`。所以这里**只挡重名**——后端是否真的实现了那条路，
     * 由启动时的默认实现抛出带后端名的可读错误，比注册期用反射猜要可靠
     * （Kotlin 接口的默认方法会出现在 `getMethods()` 里，反射判断不可信）。
     */
    fun registerProvider(provider: SubagentProvider) {
        val already = providers[provider.name]
        if (already != null) {
            throw SubagentError(
                "子 Agent 后端名 '" + provider.name + "' 已被 " +
                    already.javaClass.simpleName + " 占用，请换一个名字",
                SubagentError.DUPLICATE_PROVIDER,
            )
        }
        providers[provider.name] = provider
    }

    /** 注销一个后端。**只挡新启动，不撤销已在跑的。** */
    fun unregisterProvider(name: String) {
        providers.remove(name)
        lifecycleProviderRemoved(name)
    }

    private var lifecycleProviderRemoved: (String) -> Unit = {}

    /** 由 :app 把「后端下线」事件接到生命周期总线上。 */
    fun bindProviderRemoval(hook: (String) -> Unit) {
        lifecycleProviderRemoved = hook
    }

    fun providerNames(): List<String> = providers.keys.toList()

    fun provider(name: String): SubagentProvider? = providers[name]

    /**
     * 解析深度上限。
     *
     * @return null = `provider-managed`，即后端自己管，本层不设限
     */
    fun resolveMaxDepth(configured: Int?, providerManaged: Boolean = false): Int? {
        if (providerManaged) return null
        return configured ?: SubagentDepth.DEFAULT_MAX_DEPTH
    }

    /**
     * 启动前的**能力位校验**（照抄上游 `assertCapabilities`）。
     *
     * 逐项拒绝第一个不支持的：一次报全会让模型不知道自己该改哪一项。
     */
    fun assertCapabilities(provider: SubagentProvider, request: SubagentStartRequest, maxDepth: Int?) {
        if (request.agentPreset != null) {
            if (!provider.capabilities.agentPreset) {
                throw SubagentError(
                    "子 Agent 后端 '" + provider.name + "' 不支持选择 agent_preset，请省略该参数",
                    SubagentError.UNSUPPORTED_CAPABILITY,
                )
            }
            if (provider.inheritsParentContext) {
                // fork 一类后端铺的是父会话的历史，给它挂独立预设会自相矛盾。
                throw SubagentError(
                    "子 Agent 后端 '" + provider.name + "' 继承父级上下文，不支持独立选择 agent_preset",
                    SubagentError.UNSUPPORTED_CAPABILITY,
                )
            }
        }
        if (request.agentOptions != null && !provider.capabilities.agentOptions) {
            throw SubagentError(
                "子 Agent 后端 '" + provider.name + "' 不支持指定模型 / token 上限，请省略这些参数",
                SubagentError.UNSUPPORTED_CAPABILITY,
            )
        }
        if (request.outputSchema != null && !provider.capabilities.outputSchema) {
            throw SubagentError(
                "子 Agent 后端 '" + provider.name + "' 不支持要求结构化输出，请省略该参数",
                SubagentError.UNSUPPORTED_CAPABILITY,
            )
        }
        if (maxDepth != null && !provider.capabilities.depthLimit) {
            throw SubagentError(
                "子 Agent 后端 '" + provider.name + "' 不接受委派深度上限约束",
                SubagentError.UNSUPPORTED_CAPABILITY,
            )
        }
    }

    /**
     * 启动一次委派：先查后端、再校能力位、最后才建子 Agent。
     *
     * 顺序是契约：**任何一项不满足都必须在子 Agent 被创建之前失败**。
     */
    suspend fun startActivation(spec: SubagentActivationSpec, maxDepth: Int?): SubagentManager.StartedActivation {
        val provider = providers[spec.provider]
            ?: throw SubagentError(
                "没有注册名为 '" + spec.provider + "' 的子 Agent 后端（已注册：" +
                    providers.keys.joinToString(", ") + "）",
                SubagentError.NO_PROVIDER,
            )
        assertCapabilities(provider, spec.request, maxDepth)
        return manager.start(provider, spec)
    }

    /** 中断（授权模型见 [SubagentManager.interrupt]）。 */
    suspend fun interrupt(childId: String, authority: SubagentInterruptAuthority): Boolean =
        manager.interrupt(childId, authority)

    /**
     * 给另一个 Agent 发消息（父→子或子→父，判据见 [SubagentManager.sendMessage]）。
     *
     * @param senderSessionId 调用方自己的会话 id：子 Agent 往父会话发消息靠它识别身份。
     */
    suspend fun sendMessage(
        senderSessionId: String,
        targetId: String,
        text: String,
        delivery: SubagentDelivery = SubagentDelivery.PARENT,
    ): String = manager.sendMessage(senderSessionId, targetId, text, delivery)

    /**
     * 等待一批子 Agent 结算。
     *
     * **空转的 parked 收件箱不拖住它**（照抄上游 `waitForChildren`）：
     * 一个空闲但还挂着待投递输入的子 Agent 不该让宿主一直等下去。
     */
    suspend fun waitForChildren(childIds: List<String>): List<String> {
        val settled = ArrayList<String>()
        for (id in childIds) {
            val a = manager.getResident(id) ?: continue
            if (!a.isClosing()) continue
            settled.add(id)
        }
        return settled
    }

    /** 释放一批子 Agent；一个失败不连累其余（照抄上游的 drain 纪律）。 */
    suspend fun drain(childIds: List<String>): List<String> {
        val failed = ArrayList<String>()
        for (id in childIds) {
            try {
                val a = manager.getResident(id) ?: continue
                manager.interrupt(id, SubagentInterruptAuthority.Ancestor(a.parentSessionId))
            } catch (e: Throwable) {
                failed.add(id)
                onWarn("子 Agent " + id + " 释放失败: " + renderThrown(e))
            }
        }
        return failed
    }

    /** 当前在册的子 Agent。 */
    fun listResident(): List<Activation> = manager.listResident()

    /**
     * 同一父会话下，同一段任务正文是否已有在跑的子 Agent（见 [SubagentManager.duplicateInFlight]）。
     *
     * 工具面拿到的是 runtime 而不是 manager，所以这一层只是转发——
     * 判据仍然只有 manager 一处（AGENTS.md §1.2）。
     */
    fun duplicateInFlight(parentSessionId: String, prompt: String): String? =
        manager.duplicateInFlight(parentSessionId, prompt)

    /**
     * 某个子 Agent 当前是否仍在工作（在册且未进入关闭事务）。
     *
     * 给界面用：子会话**已经结算**之后仍然可以打开查看与续聊，
     * 但那时它不再「在跑」——界面据此决定显示「停止」还是「唤醒」。
     */
    fun isRunning(childId: String): Boolean =
        manager.getResident(childId)?.isClosing() == false

    /**
     * 彻底释放一个子 Agent 的驻留期（停 + 结算 + 释放槽位 + 出册）。
     *
     * 用户删除它时用；返回它当时是否真的在册。
     * 只调 [interrupt] 是不够的——那样它会一直挂在在册表里，删完又冒出来。
     */
    suspend fun forget(childId: String): Boolean = manager.forget(childId)
}

/** 工具层要的「路由是否合法」判定（照抄上游模型选择的配对约束）。 */
object ChildRouteCheck {
    /**
     * `provider` 与 `model` **必须成对出现**。
     *
     * 只给一个会让「换模型」变成「换供应商」或反之——而这两种在网关上的
     * 失败方式完全不同，报错完全指不到真正的原因。
     */
    fun assertPaired(provider: String?, model: String?) {
        if ((provider == null) != (model == null)) {
            throw SubagentError(
                "子 Agent 的 provider 与 model 必须同时给出（现在一个给了一��没给）",
                SubagentError.UNSUPPORTED_CAPABILITY,
            )
        }
    }

    /** 输出 schema 必须是对象根（照抄上游 `assertObjectJsonSchema`）。 */
    fun assertObjectJsonSchema(schema: JsonObject?) {
        if (schema == null) return
        val type = schema["type"] as? kotlinx.serialization.json.JsonPrimitive
        if (type?.content != "object") {
            throw SubagentError(
                "结构化输出的 schema 必须以 object 为根",
                SubagentError.UNSUPPORTED_CAPABILITY,
            )
        }
    }
}
