package com.mcp.composition.plugin

import android.content.Context
import com.mcp.FsProvider
import com.mcp.Seams
import com.mcp.ShellProvider
import com.mcp.ShellResult
import com.mcp.SubprocessProvider
import com.mcp.core.service.Services
import java.io.File

/** 对外可见的插件装载状态。PENDING 不是失败：等缺失依赖补齐后可重新扫描激活。 */
enum class PluginLoadState { DISCOVERED, PENDING, ACTIVE, FAILED, DISABLED }

data class PluginLoadStatus(
    val state: PluginLoadState,
    val missing: List<String> = emptyList(),
    val error: String? = null,
)

enum class PluginCapabilityRisk { HIGH, CRITICAL }

data class PluginCapabilityPolicy(
    val risk: PluginCapabilityRisk,
    /** 本版本是否**有该键的实现**。false = 能力位占位，谁授权都用不了。 */
    val enabled: Boolean,
    val description: String,
    /**
     * 是否需要用户**逐插件授权**才生效。
     *
     * 高危键（shell 这类「命令在哪执行」）必须为 true：装上插件 ≠ 允许它接管执行世界。
     * fs 保持 false：它是第一阶段就开放的能力，且已被「启用插件」这一道确认覆盖。
     */
    val requiresGrant: Boolean = false,
)

/**
 * 能力键安全白名单 —— 它是**授权边界**，不是「已知键列表」。
 *
 * 每个键有两个开关，含义不同，别混为一谈：
 *  - [PluginCapabilityPolicy.enabled]：这个键**能不能被实现**。false = 版本还没做，谁授权都没用；
 *  - [PluginCapabilityPolicy.requiresGrant]：真正做得到，但**必须用户逐插件点过授权**。
 *
 * 为什么要有第二档：fs 替换的是「文件读写走哪」，shell 替换的是「命令在哪执行」——
 * 后者等于把整台设备的命令执行权交给插件脚本。硬拒绝（第一版的做法）挡住了能力本身，
 * 与「一切皆插件」的目标矛盾；无条件放行又等于任何装进来的插件都能静默接管。
 * 所以改成「能力可用 + 用户显式授权」：默认不授予，用户点了才生效，禁用插件即撤销。
 */
object PluginCapabilityWhitelist {
    /** 键不存在或被版本禁用时的统一文案（保持原文案，测试与 UI 都依赖它）。 */
    const val PRIVILEGE_ERROR = "该能力键需要更高权限，当前版本不提供"

    /** 键存在、但用户没授权这个插件使用它。 */
    const val NOT_GRANTED_ERROR = "该能力需要用户授权后才能启用"

    val policies = mapOf(
        "fs" to PluginCapabilityPolicy(
            PluginCapabilityRisk.HIGH, enabled = true, description = "文件系统后端",
        ),
        "shell" to PluginCapabilityPolicy(
            PluginCapabilityRisk.CRITICAL, enabled = true, description = "命令执行",
            requiresGrant = true,
        ),
        "subprocess" to PluginCapabilityPolicy(
            PluginCapabilityRisk.CRITICAL, enabled = true, description = "后台常驻进程",
            requiresGrant = true,
        ),
        "llm" to PluginCapabilityPolicy(
            PluginCapabilityRisk.CRITICAL, enabled = true, description = "模型调用通道",
            requiresGrant = true,
        ),
    )

    /**
     * 校验一个键**能不能用**（不看授权）。
     *
     * @throws SecurityException 键不存在，或本版本没有该键的实现
     */
    fun check(key: String) {
        val policy = policies[key]
        if (policy == null || !policy.enabled) throw SecurityException(PRIVILEGE_ERROR + ": " + key)
    }

    /**
     * 校验某个插件是否被允许用这个键：先看能力位，再看用户授权。
     *
     * @param granted 该插件当前被授予的键（见 [PluginProvidesGrant]）
     * @throws SecurityException 能力位不可用，或用户没授权
     */
    fun checkGranted(key: String, granted: Set<String>) {
        check(key)
        val policy = policies.getValue(key)
        if (policy.requiresGrant && key !in granted) {
            throw SecurityException(NOT_GRANTED_ERROR + ": " + key)
        }
    }

    /** 这个键是否需要用户授权。 */
    fun needsGrant(key: String): Boolean = policies[key]?.requiresGrant == true

    /** 一个插件声明里**需要用户授权**的那些键（启用确认弹窗据此列出）。 */
    fun grantRequiredKeys(keys: Collection<String>): List<String> =
        keys.filter { needsGrant(it) && policies[it]?.enabled == true }.distinct().sorted()
}
/**
 * 某个插件被用户授予的能力键。
 *
 * ## 为什么单独一个存储，而不是塞进 [PluginPrefs] 的「插件开关」
 *
 * 「启用插件」与「允许它接管命令执行」是两件事：前者是「跑不跑」，后者是「能碰什么」。
 * 合成一个布尔之后，用户想「留着插件、但不让它换 shell」就无路可走，只能整个禁用。
 *
 * ## 默认拒绝
 *
 * 没有任何记录 = 没授权。这也意味着**升级后不会自动获得 shell**：
 * 老用户的 prefs 里本来就没有这些记录，行为与升级前一致（那时 shell 是硬拒绝）。
 */
object PluginProvidesGrant {
    private const val PREF_FILE = "plugin_provides_grant"
    private const val PREFIX = "granted_"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)

    /** 该插件当前被授权的键（空集 = 什么都没授权）。 */
    fun granted(context: Context, pluginId: String): Set<String> =
        prefs(context).getStringSet(PREFIX + pluginId, emptySet())?.toSet() ?: emptySet()

    /** 记录授权（整表替换，不做增量合并：撤销与授予走同一条路，少一套分支）。 */
    fun set(context: Context, pluginId: String, keys: Collection<String>) {
        val p = prefs(context)
        if (keys.isEmpty()) {
            p.edit().remove(PREFIX + pluginId).apply()
        } else {
            // 必须传一个新的可变副本：SharedPreferences 不会复制传入的 Set，
            // 直接传外部集合会在后续改动时让磁盘上的值「莫名变化」。
            p.edit().putStringSet(PREFIX + pluginId, HashSet(keys)).apply()
        }
    }

    /** 插件卸载时清掉：重装应当重新征求授权，而不是继承上一次的允许。 */
    fun clear(context: Context, pluginId: String) {
        prefs(context).edit().remove(PREFIX + pluginId).apply()
    }
}

/**
 * provides 的唯一编排点：先白名单、再依赖检查，最后原子替换并登记卸载 disposer。
 *
 * ## 一个实例服务所有插件（不可重入）
 *
 * 早先 `undo` 是**实例字段**：`activate` 一进来先 `undo = null`。
 * 这意味着两个插件先后启用时，第二个会把第一个的撤销句柄直接冲掉 ——
 * 第一个插件的 fs 后端从此再也撤不回来（禁用它时还报「已禁用」，
 * 但文件工具访问的仍是它的沙箱）。现场症状是「插件停用了，文件还指着它的目录」。
 *
 * 现在 undo 是**局部变量**，每个插件各自拿到自己那一份，互不干扰。
 * 同时显式拒绝「同一个实例被重入调用」：那只会说明编排层把状态放错了地方，
 * 而这类错误在运行期的表现极难归因（表现为某次禁用没生效），必须在发生时就炸出来。
 *
 * @param bashRunner       跑插件脚本（一次性、拿全部输出后返回）。
 * @param bashRunnerStream 跑插件脚本并**逐行回调** stdout —— 只有 `llm` 用得上。
 *                         它必须走**宿主自有**的执行通道，不能走 `Seams.Shell`：
 *                         那个键可能正被另一个插件接管，会让「插件的模型」通过
 *                         「插件的 shell」跑起来，一旦那个 shell 也坏了就形成死循环，
 *                         而且错误归因会变得完全无法解释。
 */
class PluginProvidesRegistrar(
    private val bashRunner: (Context, String, Long) -> String,
    private val bashRunnerStream: (Context, String, Long, (String) -> Unit) -> Unit,
) {

    /** 防止同一实例被并发重入：本类的 undo 是每个插件私有的，重入必然串台。 */
    private val inFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    fun activate(
        context: Context,
        pluginId: String,
        root: File,
        specs: List<PluginProvideSpec>,
    ): Pair<PluginLoadStatus, (() -> Unit)?> {
        if (specs.isEmpty()) return PluginLoadStatus(PluginLoadState.ACTIVE) to null
        if (!inFlight.compareAndSet(false, true)) {
            return PluginLoadStatus(
                PluginLoadState.FAILED,
                error = "provides 激活被重入调用（编排层应按插件分别持有注册器）",
            ) to null
        }
        try {
            // 白名单先于一切：一个不该被放行的键，不该先去做依赖检查（那会暴露插件目录结构）。
            // 第二道是**用户授权**：能力位放行 ≠ 这个插件获准用它。两者的错误文案必须分得开，
            // 否则用户看到「需要更高权限」会以为版本不支持，而实际只是没在弹窗里点同意。
            val granted = PluginProvidesGrant.granted(context, pluginId)
            specs.forEach { PluginCapabilityWhitelist.checkGranted(it.key, granted) }
            val missing = PluginProvidesDependencies.missing(context, root, specs)
            // 缺依赖不是失败：停在 PENDING 等补齐，用户能看懂缺什么。
            if (missing.isNotEmpty()) return PluginLoadStatus(PluginLoadState.PENDING, missing) to null

            // 每个插件自己的撤销动作，**局部**。全部成功才算激活；中途失败要回滚已装上的。
            val undos = ArrayList<() -> Unit>(specs.size)
            try {
                for (spec in specs) {
                    val impl = spec.scriptImpl()
                        ?: throw IllegalArgumentException("provides 仅支持有效的 script impl: " + spec.key)
                    when (spec.key) {
                        "fs" -> {
                            val provider: FsProvider = PluginFsProvider(pluginId, root, impl) { script, timeout ->
                                bashRunner(context, script, timeout)
                            }
                            undos.add(Services.replace(Seams.Fs, provider))
                        }
                        // shell 与 fs 同形：一次调用换一次 RPC，失败**不回落** PRoot ——
                        // 回落等于「用户以为命令跑在插件给的沙箱里，实际跑在本机」。
                        "shell" -> {
                            val provider: ShellProvider = PluginShellProvider(pluginId, root, impl) { script, timeout ->
                                bashRunner(context, script, timeout)
                            }
                            // 必须走门面，不能直接 Services.replace(Seams.Shell, ...)：
                            // executeBash 每次开头都会 selectBackend() 无条件换回 PRoot，
                            // 直接把键换掉等于「插件的 shell 活不过第一次调用」。
                            undos.add(com.mcp.CapabilityRegistry.takeOverShellByPlugin(pluginId, provider))
                        }
                        // 模型通道：插件自己实现「模型从哪来」。
                        // 与另三个键不同，它注册的是一个**工厂**（() -> LLMClient?），
                        // 因为 LLMClient 要按请求构造，不能是单例。
                        "llm" -> {
                            val clientFactory: () -> com.mcp.llm.LLMClient? = {
                                PluginLlmClient(pluginId, root, impl) { invocation, timeout, onLine ->
                                    bashRunnerStream(context, invocation, timeout, onLine)
                                }
                            }
                            undos.add(Services.replace(com.mcp.llm.LlmSeams.PluginClient, clientFactory))
                        }
                        "subprocess" -> {
                            val provider: SubprocessProvider = PluginSubprocessProvider(
                                pluginId, root, impl,
                            ) { script, timeout -> bashRunner(context, script, timeout) }
                            // 与 shell 一样必须走门面：AsyncTaskTools / BashTaskManager 也各自
                            // 调 selectBackend()，直接写注册表会被下一次调用当场顶掉。
                            undos.add(com.mcp.CapabilityRegistry.takeOverSubprocessByPlugin(pluginId, provider))
                        }
                        // 白名单已经挡掉其它键；走到这里说明白名单与实现表不同步，
                        // 必须显式失败而不是「静静地什么都没做」。
                        else -> throw IllegalStateException("provides 键已放行但没有实现: " + spec.key)
                    }
                }
            } catch (e: Exception) {
                // 回滚：已经换上的后端要撤回去，否则「激活失败」却留下了副作用。
                // 逆序撤销，与 DisposableBag 的语义一致。
                for (u in undos.reversed()) runCatching { u() }
                throw e
            }
            val undo: () -> Unit = {
                // 撤销时同样逆序。每个动作自身幂等（ServiceRegistry 按「名字 + 值」删）。
                for (u in undos.reversed()) runCatching { u() }
            }
            return PluginLoadStatus(PluginLoadState.ACTIVE) to undo
        } catch (e: Exception) {
            return PluginLoadStatus(PluginLoadState.FAILED, error = e.message ?: e.javaClass.simpleName) to null
        } finally {
            inFlight.set(false)
        }
    }
}
