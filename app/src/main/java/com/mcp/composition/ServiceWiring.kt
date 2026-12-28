package com.mcp.composition

import android.content.Context
import com.mcp.core.service.Services
import com.mcp.core.prompt.PromptSeams
import com.mcp.deepseek.AuthPrefs
import com.mcp.llm.LlmSeams
import com.mcp.toolbox.Toolbox

/**
 * 组合根里依赖倒置注入点（provider）的**唯一**注册处。
 *
 * 依据：docs/plugin-refactor/README.md 阶段零第三行（「5 个手写 `var xxxProvider` 搬进同一个注册表」）、
 * 02-seams.md §6.1（键表唯一真源）、§6.2（一个 context 一个注册表）。
 *
 * ## 为什么要有这一处
 *
 * 改造前 5 个 provider 的赋值散在三个地方：
 *
 *  - `ToolRuntimeFactory.create`（LiteRT / MNN / 记忆索引）—— 运行时可能被 destroy 后重建，
 *    每次重建都会**再赋一次值**；
 *  - `ChatBridge.init`（Web 自动化驱动 / MCP 清单）—— 只在主聊天页构造时才跑，
 *    微信 responder 与 Xposed 通道各有自己的一份赋值；
 *  - `WeixinLlmResponder` / `XposedChannelEngine` 构造点（MCP 清单）。
 *
 * 于是「加第 6 个注入点」时没有任何机制提醒你「还有两个初始化路径没接」——
 * 漏了不报错、不抛异常，只表现为某条渠道的提示词少了某段。
 *
 * 现在只有两跳：
 *  1. [ensureRegistered] 注册**一次**（幂等），且先于任何消费方；
 *  2. 所有消费方从 `Services.get(PromptSeams.Xxx / LlmSeams.Xxx)` 现取。
 *
 * 漏注册会在启动时被 `Services.verify` 直接点名（不是等到用户切后端才看到「尚未就绪」）。
 *
 * ## 为什么注册点放在「先于 ToolRuntime 创建」的位置
 *
 * 有几个消费方比 ToolRuntime 更早：设置页的人设预览会 `new SystemPromptComposer(...)`
 * 拼提示词、微信 responder 由设置页自己建、`ToolRuntimeHolder` 是惰性单例（用户不进聊天页就没人建它）。
 * 若把注册写死在 `ToolRuntimeFactory.create` 里，这些路径读到的永远是「未注册」，
 * 而它们都带兜底（空串 / 可用），于是**静静地少一段提示词**——正是这次要消掉的那类问题。
 *
 * 选的是 `App.onCreate`：进程内所有入口（Activity、Xposed 引擎、后台任务）之前，且只跑一次。
 */
object ServiceWiring {

    /** 是否已经注册过（幂等闸门；[Services.provide] 对同名服务是硬失败，不能重复调）。 */
    @Volatile
    private var registered = false

    /** 注册用的锁：`App.onCreate` 与测试可能并发进来。 */
    private val lock = Any()

    /**
     * 一次性注册全部注入点。**幂等**，可在任意入口重复调用。
     *
     * @param context    应用上下文（内部取 applicationContext）
     * @param auth       读到当前后端与本地模型配置的偏好（默认新建）
     * @param toolbox    LiteRT 工具执行器；null 表示「此刻还没有工具箱」——
     *                   这时 LiteRT provider 只会在真正取实例时去 [toolboxOf] 现取
     *                   （组合根跑起来之后就有值了，见 `ToolRuntime`）
     */
    fun ensureRegistered(
        context: Context,
        auth: AuthPrefs = AuthPrefs(context),
        toolbox: Toolbox? = null,
    ) {
        synchronized(lock) {
            if (registered) return
            val ctx = context.applicationContext

            // ── 提示词侧（:core） ───────────────────────────────────────
            //
            // 三路都是**现取**：记忆会在会话中途被写入，远程 MCP / 插件会在运行期启停。
            // 装配时算一次就等于「新记的东西要重启 App 才生效」，这是原 provider 形态刻意避免的。
            Services.provide(PromptSeams.McpContext) { remoteRegistryOf()?.describeForPrompt().orEmpty() }
            Services.provide(PromptSeams.MemoryIndex) { memoryIndexText(ctx) }
            Services.provide(PromptSeams.MemoryAvailable) {
                com.mcp.memory.MemoryPrefs.isEnabled(ctx)
            }

            // ── 模型后端侧（:llm） ──────────────────────────────────────
            Services.provide(LlmSeams.LitertClient) { litertClient(ctx, auth, toolbox) }
            Services.provide(LlmSeams.MnnClient) { mnnClient(auth) }
            Services.provide(LlmSeams.WebAutomationDriver) {
                com.mcp.WebAutomationDriverImpl(ctx, auth)
            }
            // 插件模型通道：**默认为空**。没插件接管时返回 null，工厂按内置后端走，
            // 行为与改造前一模一样；有插件接管时由 provides 用 Services.replace 换掉这个值。
            Services.provide(LlmSeams.PluginClient) { null }

            // 注册完立刻自检：新加键但忘了在这里注册 → 启动即失败并列出全部缺失项。
            // 这是「加第 6 个注入点时有机制提醒」的落点（PromptSeams.All / LlmSeams.All 是清单真源）。
            Services.verify(PromptSeams.All + LlmSeams.All)
            registered = true
            com.mcp.LogStore.i("SERVICE", "注入点注册完成: " + Services.providedNames())
        }
    }

    /** 测试用：忘掉「已注册」这件事（服务本身由测试自己 provide / 撤销）。 */
    internal fun resetForTest() {
        synchronized(lock) { registered = false }
    }

    // ── 下面四个是 provider 的实现体 ──────────────────────────────────
    //
    // 都是 private：外界只该看到「注册了哪几个键」，不该绕过注册表直接调实现。
    // 每个都自带兜底——兜底是 AGENTS.md §1.4 的要求（可读错误，不许 NPE），
    // 与「框架没接上就该启动失败」不冲突：后者由上面的 Services.verify 负责，
    // 走到这里说明服务已注册，剩下的 null / 异常只可能是「用户没配置」或「运行时暂时没建好」。

    /**
     * 记忆索引行；任何异常吞成空串（记忆读不出来不该让整轮对话失败）。
     *
     * 只要记忆库开着就注入索引 —— 原先这里还卡着第二个开关（memory_inject），
     * 用户开了记忆库却仍看不到记忆，第一反应只会是「功能坏了」。
     * 「不想让模型看见」的正确表达是停用那几条记忆，而不是再给一个总闸。
     */
    private fun memoryIndexText(ctx: Context): String = runCatching {
        if (!com.mcp.memory.MemoryPrefs.isEnabled(ctx)) ""
        else com.mcp.memory.MemoryHub.indexForPrompt(ctx)
    }.getOrElse { e ->
        com.mcp.LogStore.w("MEMORY", "组装记忆索引失败: " + e.message)
        ""
    }

    /**
     * 远程 MCP 注册表；运行时还没建（用户没进聊天页）时返回 null，清单按空处理。
     *
     * 刻意**不**调 `ToolRuntimeHolder.get(...)` 去「顺手建一个」：那会触发完整的工具装配，
     * 而本函数的调用点可能只是设置页预览一次提示词。
     */
    private fun remoteRegistryOf(): com.mcp.McpRemoteRegistry? =
        com.mcp.composition.ToolRuntimeHolder.current()?.remoteRegistry

    /** 当前工具箱：优先用显式传入的，否则取运行时已经装好的那份。 */
    private fun toolboxOf(explicit: Toolbox?): Toolbox? =
        explicit ?: com.mcp.composition.ToolRuntimeHolder.current()?.toolbox

    /**
     * LiteRT 本地模型客户端；模型路径为空 → null（用户没导入模型，走 Noop 的可读提示）。
     *
     * :llm 不依赖 :litert（后者含 native 库），故由 app 用 provider 解耦。
     */
    private fun litertClient(ctx: Context, auth: AuthPrefs, explicitToolbox: Toolbox?): com.mcp.llm.LLMClient? {
        val path = auth.getLiteRtModelPath()
        if (path.isBlank()) return null
        val backend = runCatching {
            com.mcp.litert.LiteRtBackend.valueOf(auth.getLiteRtBackend())
        }.getOrDefault(com.mcp.litert.LiteRtBackend.CPU)
        return com.mcp.litert.LiteRtClient(
            config = com.mcp.litert.LiteRtConfig(
                modelPath = path,
                backend = backend,
                cacheDir = ctx.cacheDir.path,
                temperature = auth.getLiteRtTemperature(),
                topK = auth.getLiteRtTopK(),
                topP = auth.getLiteRtTopP(),
                nativeLibraryDir = ctx.applicationInfo.nativeLibraryDir,
                maxNumTokens = auth.getLiteRtMaxTokens(),
                // 工具执行器：与 OpenAI 分支共用同一个 Toolbox 实例，
                // LiteRtToolAdapter 桥接后由 LiteRT 调用、走项目的 dispatch。
                // 取实例时才解析（而不是注册时算死）：运行时可能被 destroy 后重建。
                toolbox = toolboxOf(explicitToolbox),
            )
        )
    }

    /** MNN 本地模型客户端；模型目录为空 → null（用户没配置，走 Noop 的可读提示）。 */
    private fun mnnClient(auth: AuthPrefs): com.mcp.llm.LLMClient? {
        val dir = auth.getMnnModelDir()
        if (dir.isBlank()) return null
        return com.mcp.mnn.MnnClient(
            config = com.mcp.mnn.MnnConfig(
                modelDir = dir,
                backendType = auth.getMnnBackend(),
                threadNum = auth.getMnnThreads(),
                maxNewTokens = auth.getMnnMaxOutput(),
            )
        )
    }
}
