package com.mcp.core.prompt

import com.mcp.core.service.ServiceKey
import com.mcp.core.service.Services

/**
 * 长期记忆的**进程级**登记处（:core 侧）—— 取数函数与「记忆库开着吗」两路信号。
 *
 * ## 为什么是「注册表键 + 这一个 object」两层，而不是全塞进注册表
 *
 * 取数函数（[PromptSeams.MemoryIndex]）与开关（[PromptSeams.MemoryAvailable]）都在进程级注册表上。
 * 两者都由组合根注册一个**现取**函数，用户切换偏好不必改注册表；函数返回什么才由偏好决定。
 * 单独留这个 object 只是给消费方保留「读索引 / 读开关」的语义入口，不再保存第二份 provider。
 *
 * 测试与极少数绕过 `Application` 的宿主入口允许没有注册：索引按空串、开关按可用处理。
 * 正常 App 进程的漏注册由组合根 `Services.verify` 启动即失败，不会静默落到这两条兜底。
 *
 * ## 取数为什么用注册表键而不是这个 object 上的 var
 *
 * 原来是 `MemoryIndexBinding.provider` 一个 `@Volatile var`，每加一个注入点就多一个这样的 var，
 * 没有任何地方能列出「这台设备一共接了哪几路」。现在 [current] 从 [PromptSeams.MemoryIndex] 现取，
 * 注册只在 app 的 `ServiceWiring` 一处，`Services.verify` 在启动时校验是否漏注册。
 *
 * 反例（别改回来）：把 provider 缓存进本对象的字段。注册可能晚于第一次读取
 * （设置页预览、单测、微信 responder 都早于 ToolRuntime），缓存会把「晚注册」变成永久缺失。
 *
 * 取数失败必须返回空串（记忆读不出来不该让整轮对话报错）。
 */
object MemoryIndexBinding {

    /**
     * 取数函数所在的键（转发到 [PromptSeams.MemoryIndex]）。
     *
     * **只为兼容既有调用方与测试**而保留的别名：新代码请直接用 [PromptSeams.MemoryIndex]，
     * 免得「键定义在哪」出现第二个入口。这里不设 var —— 它不再是可赋值字段。
     */
    val providerKey: ServiceKey<() -> String> get() = PromptSeams.MemoryIndex

    /**
     * 记忆能力是否可用（记忆库总开关）。
     *
     * 为什么单独一个信号、而不是用「索引返回空串」判断：空串有两种含义 ——
     * 「库是空的」和「功能被关掉了」。前者要注入用法规范（否则永远不会有第一条记忆），
     * 后者不能注入（工具会返回 memory_disabled，规范只会误导模型去调用一个被禁的功能）。
     *
     * 未接线（null）时按**可用**处理：微信 responder / 单测可能早于 ToolRuntime 构造 composer，
     * 此时宁可多给一段说明，也不要让「有工具却不说怎么用」重新出现。
     */
    fun currentAvailability(): Boolean = Services.get(PromptSeams.MemoryAvailable)?.invoke() ?: true

    /** 安全取一次索引；任何异常都吞成空串（并保留可读日志的责任交给提供者自己）。 */
    fun current(): String =
        runCatching { Services.get(PromptSeams.MemoryIndex)?.invoke().orEmpty() }.getOrDefault("")

    /**
     * 记忆是否处于可写可检索状态。取数异常按**可用**处理：读开关失败不该让整段规范消失，
     * 真实原因会由工具调用的错误回执说清楚。
     */
    fun isAvailable(): Boolean = runCatching { currentAvailability() }.getOrDefault(true)
}
