package com.mcp

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.mcp.core.service.ServiceKey
import com.mcp.core.service.Services
import java.io.File

/**
 * 能力接缝（Capability Seam）—— 借鉴 DeepSeek Harness「接口 / Provider / Consumer」三位一体。
 *
 * 每个能力拆成三个角色：
 * - Service Definition（接口）：[FsProvider] / [ShellProvider] / [SubprocessProvider]。
 * - Service Provider（实现）：本地 SAF / PRoot（当前），未来可加远程沙箱（e2b）等。
 * - Consumer（使用方）：`FileTools` / `runBash` / `run_bash_bg` 等工具只依赖接口，不感知具体后端。
 *
 * 消费方统一经 [Services]（进程级唯一注册表）按 [Seams] 的键取当前 Provider；切换执行世界
 * （本地 / PRoot / 远程沙箱）只需换掉那个键上的实现，一套 file/bash 工具即全换。
 * 键表是 [Seams]（fs / shell / subprocess），**只此一份**；为什么不能再写第二个同名字符串键，见 [Seams] 注释。
 */

// ─────────────────────────────────────────────
//  文件系统接缝（FsProvider）
// ─────────────────────────────────────────────

/** 文件访问目标：直接 File 或 SAF DocumentFile；由 [FsProvider.resolveTarget] 产出。 */
sealed class FileTarget {
    class FileRef(val file: File) : FileTarget()
    class SafRef(val doc: DocumentFile, val displayPath: String) : FileTarget()
    class None(val file: File) : FileTarget()
}

/** 文件系统能力接口。file 工具族只依赖本接口，Provider 可换。 */
interface FsProvider {
    val id: String

    /** 将路径解析为访问目标（含敏感文件拒绝、私有路径、权限与 SAF 判定）。返回 (目标, 错误)。 */
    fun resolveTarget(ctx: Context, path: String): Pair<FileTarget, String?>
}

/** 敏感凭据文件名单（对齐官方 confine.go deny 名单，防凭据泄露/误改）。 */
private val SENSITIVE_FILE_NAMES = listOf(
    ".env", ".git-credentials", ".netrc", ".npmrc", ".pypirc",
    "id_rsa", "id_ed25519", "id_dsa", "id_ecdsa",
    "local.properties", "keystore", "debug.keystore", "secrets.properties", "signing.properties"
)
private val SENSITIVE_EXTENSIONS = listOf(".pem", ".key", ".jks", ".bks", ".p12", ".pfx", ".keystore")

/**
 * 敏感路径检查：命中凭据文件名单返回面向模型的**纯文本**原因，否则 null。
 * 读与写统一拒绝（防模型把凭据文件内容回给用户，或被误改），错误文案指明原因。
 *
 * ⚠️ 必须返回纯文本，不能是已封装好的 error 信封：本函数与 [checkStoragePerm] 汇入同一个
 * [FsProvider.resolveTarget] 出口，而 14 处消费点会**无条件**再包一层 error 信封。
 * 此前这里返回的是完整信封，于是命中敏感文件时模型收到双层信封的非法 JSON ——
 * chat.html 的 isToolError 解析失败 return false，UI 把这次「凭据文件被拒」显示成**绿色成功气泡**。
 */
private fun sensitiveDeny(path: String): String? {
    val norm = path.replace('\\', '/').trimEnd('/')
    val fileName = norm.substringAfterLast('/')
    val matched = SENSITIVE_FILE_NAMES.any { fileName == it } ||
        SENSITIVE_EXTENSIONS.any { fileName.endsWith(it) }
    if (!matched) return null
    return "路径指向敏感凭据文件（$fileName），为避免凭据泄露或误改已被拒绝。如需处理请用户手动操作，或改用 SAF 授权目录。"
}

/** 绝对路径直接使用；相对路径解析为 filesDir 下的路径。 */
private fun resolvePath(ctx: Context, path: String): File =
    if (path.startsWith("/")) File(path) else File(ctx.filesDir, path)

/** 检查是否为应用私有路径（不需要存储权限）。 */
private fun isAppPrivate(ctx: Context, file: File): Boolean {
    val canonical = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
    val roots = listOfNotNull(ctx.dataDir, ctx.filesDir, ctx.cacheDir, ctx.getExternalFilesDir(null))
        .map { dir -> runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath } }
        .distinct()
    return roots.any { prefix -> canonical.startsWith(prefix) }
}

/**
 * 检查外部存储权限。
 * @return null 表示有权限；非 null 返回错误提示字符串。
 */
private fun checkStoragePerm(ctx: Context, file: File): String? {
    if (isAppPrivate(ctx, file)) return null

    if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.MANAGE_EXTERNAL_STORAGE) ==
        PackageManager.PERMISSION_GRANTED) {
        return null
    }

    return when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
            val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_MEDIA_IMAGES) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) null else
                "需要存储权限（Android 13+）。请进入 系统设置 > 应用 > MCP Agent > 权限 > 文件与媒体 授权，或使用安全访问（saf_open_directory）或应用内部路径（${ctx.filesDir}）"
        }
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
            val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) null else
                "需要 READ_EXTERNAL_STORAGE 权限。请进入 系统设置 > 应用 > MCP Agent > 权限 > 存储 授权，或使用安全访问（saf_open_directory）或应用内部路径（${ctx.filesDir}）"
        }
        else -> null
    }
}

/**
 * 本地文件系统 Provider：复用现状的 File / SAF 双重后端。
 *
 * 智能获取文件访问目标，优先级：
 * 1. 应用私有目录 → 直接 File 访问（无需权限）
 * 2. 公共路径 + 有权限 → File（优先于 SAF）
 * 3. 无权限但 SAF 已注册 → DocumentFile（安全访问，无需权限）
 */
object LocalFsProvider : FsProvider {
    override val id = "local"

    override fun resolveTarget(ctx: Context, path: String): Pair<FileTarget, String?> {
        val sensitiveErr = sensitiveDeny(path)
        if (sensitiveErr != null) return FileTarget.None(File(path)) to sensitiveErr

        val file = resolvePath(ctx, path)

        // 1. 应用私有目录 → 直接 File
        if (isAppPrivate(ctx, file)) {
            val canon = runCatching { file.canonicalPath }.getOrNull()
            if (canon != null && canon != file.absolutePath) {
                val canonErr = sensitiveDeny(canon)
                if (canonErr != null) return FileTarget.None(file) to canonErr
            }
            return FileTarget.FileRef(file) to null
        }

        // 2. 公共路径 → 先检查权限
        val permErr = checkStoragePerm(ctx, file)
        if (permErr == null) {
            val canonPub = runCatching { file.canonicalPath }.getOrNull()
            if (canonPub != null && canonPub != file.absolutePath) {
                val canonErr = sensitiveDeny(canonPub)
                if (canonErr != null) return FileTarget.None(file) to canonErr
            }
            return FileTarget.FileRef(file) to null
        }

        // 3. 无权限，尝试 SAF 作为备选方案
        val safDoc = SafManager.resolveToDocumentFile(file.absolutePath)
        if (safDoc != null) return FileTarget.SafRef(safDoc, file.absolutePath) to null

        return FileTarget.None(file) to permErr
    }
}

// ─────────────────────────────────────────────

// ─────────────────────────────────────────────
//  SAF 兜底装饰器：谁都能提供文件系统，但「安卓的存储现实」由宿主管
// ─────────────────────────────────────────────

/**
 * 给任意 [FsProvider] 补上 SAF 兜底。
 *
 * ## 它解决的具体问题
 *
 * 插件只回 `FileTarget.FileRef`（普通路径），它的协议里没有 DocumentFile。
 * 一旦插件接管 fs，用户在设置页通过 SAF 授权的那些目录就**全部打不开** ——
 * 不是权限不足，而是「权限不足时改用 SAF」这一步根本没人做：
 * 内置实现自己做（[LocalFsProvider] 第 3 步），插件不做，也没机制替它做。
 *
 * ## 只兜「无权限」这一种情况，别越界
 *
 * SAF 兜底只在「这个路径 App 确实访问不了」时才该发生。
 * 如果内层返回的是它能访问的普通文件，就原样放行 ——
 * 否则插件特意指到别处（例如重定向到自己的沙箱）会被兜底逻辑拽回 SAF 根，行为就错了。
 *
 * 判定用 [checkStoragePerm]：null 表示有权限，非 null 才是「只能靠 SAF」。
 * 这与 [LocalFsProvider] 用的是同一个函数，两条路不会走出两种结论。
 *
 * ## 已明确拒绝（None + 错误）的情况一律原样透传
 *
 * 内层说「我不允许访问这个路径」（含 `..` 拦截、敏感文件拒绝）是有意为之，
 * 这里再兜一次 SAF 等于绕过那道判定 —— 安全边界不允许被装饰器软化。
 */
/** SAF 兜底的判定（纯函数，便于单测；真正的文件访问仍在 [SafBackedFsProvider] 里）。 */
internal object SafFallback {
    /**
     * 是否应当改写为 SAF 目标。
     *
     * 三种情况一律不改：
     *  - [error] 非空：内层明确拒绝（含 `..` 拦截、敏感文件），装饰器不许把它软化；
     *  - 内层已经给了 [FileTarget.SafRef]：它自己就做了兜底，别重复包装；
     *  - 内层给的是 [FileTarget.None] 且无错误：「查无此路径」不是「没权限」，兜了也没用。
     *
     * 只有 [FileTarget.FileRef] 需要再确认一次「App 到底能不能读它」。
     */
    fun shouldRewrite(target: FileTarget, error: String?): Boolean =
        error == null && target is FileTarget.FileRef
    /**
     * 按判定决定最终目标；[saf] 只在**确实需要改写**时被调用一次。
     *
     * 把这一步做成纯函数是为了可测：真正访问 SAF 要 Context，而单测里造不出 Context。
     * 装饰器只负责提供 [saf] 的具体实现（权限检查 + SafManager 解析）。
     */
    fun decide(
        target: FileTarget,
        error: String?,
        saf: (File) -> FileTarget?,
    ): Pair<FileTarget, String?> {
        if (!shouldRewrite(target, error)) return target to error
        val file = (target as FileTarget.FileRef).file
        return saf(file)?.let { it to null } ?: (target to null)
    }
}

class SafBackedFsProvider(private val inner: FsProvider) : FsProvider {

    override val id: String = inner.id

    override fun resolveTarget(ctx: Context, path: String): Pair<FileTarget, String?> {
        val (target, error) = inner.resolveTarget(ctx, path)
        // 判定与改写都在 [SafFallback.decide] 里（那份是纯函数，有单测）。
        // 这里只提供「怎么真的拿到 SAF 目标」：先确认 App 确实没权限，再问 SafManager。
        return SafFallback.decide(target, error) { file ->
            val denied = checkStoragePerm(ctx, file) != null
            if (!denied) return@decide null
            runCatching { SafManager.resolveToDocumentFile(file.absolutePath) }.getOrNull()
                ?.let { FileTarget.SafRef(it, file.absolutePath) }
        }
    }
}

//  Shell 接缝（ShellProvider）
// ─────────────────────────────────────────────

/** 一次 shell 执行的结果。 */
data class ShellResult(
    val exitCode: Int,
    val output: String,
    val timedOut: Boolean = false,
    val truncated: Boolean = false
)

/** Shell 执行能力接口（对应 run_bash / proot_status）。 */
interface ShellProvider {
    val id: String
    val lastError: String?
    fun isReady(ctx: Context): Boolean
    suspend fun ensureInitialized(ctx: Context, onProgress: (String) -> Unit = {}): Boolean
    fun execute(
        ctx: Context,
        script: String,
        timeoutSeconds: Long = 300L,
        onLine: ((String) -> Unit)? = null
    ): ShellResult
    fun status(ctx: Context): String
}

/** PRoot Debian Linux Provider（当前唯一实现）。 */
object ProotShellProvider : ShellProvider {
    override val id = "proot"
    override val lastError: String? get() = ProotEnvironment.lastError
    override fun isReady(ctx: Context): Boolean = ProotEnvironment.isReady(ctx)
    override suspend fun ensureInitialized(ctx: Context, onProgress: (String) -> Unit): Boolean =
        ProotEnvironment.ensureInitialized(ctx, onProgress)
    override fun execute(
        ctx: Context,
        script: String,
        timeoutSeconds: Long,
        onLine: ((String) -> Unit)?
    ): ShellResult {
        val result = ProotEnvironment.execute(ctx, script, timeoutSeconds, onLine)
        return ShellResult(result.exitCode, result.output, result.timedOut, result.truncated)
    }
    override fun status(ctx: Context): String = ProotEnvironment.status(ctx)
}

// ─────────────────────────────────────────────
//  子进程接缝（SubprocessProvider）
// ─────────────────────────────────────────────

/** 后台子进程能力接口（对应 run_bash_bg / async_task / bash_task_*）。 */
interface SubprocessProvider {
    val id: String

    /** 后台启动常驻进程，stdout/stderr 追加到 [logFile]；调用方持有返回的 Process 并负责销毁。 */
    fun start(ctx: Context, script: String, logFile: File): Process
}

/** PRoot 常驻进程 Provider（root 模式关闭 / 无 root 时的实现）。 */
object ProotSubprocessProvider : SubprocessProvider {
    override val id = "proot"
    override fun start(ctx: Context, script: String, logFile: File): Process =
        ProotEnvironment.startDetached(ctx, script, logFile)
}

/** 原生 chroot Debian Linux Provider（root 模式开启时的零损耗后端）。 */
object NativeChrootShellProvider : ShellProvider {
    override val id = "native-chroot"
    override val lastError: String? get() = NativeChrootEnvironment.lastError
    override fun isReady(ctx: Context): Boolean = NativeChrootEnvironment.isReady(ctx)
    override suspend fun ensureInitialized(ctx: Context, onProgress: (String) -> Unit): Boolean =
        NativeChrootEnvironment.ensureInitialized(ctx, onProgress)
    override fun execute(
        ctx: Context,
        script: String,
        timeoutSeconds: Long,
        onLine: ((String) -> Unit)?
    ): ShellResult {
        val result = NativeChrootEnvironment.execute(ctx, script, timeoutSeconds, onLine)
        return ShellResult(result.exitCode, result.output, result.timedOut, result.truncated)
    }
    override fun status(ctx: Context): String = NativeChrootEnvironment.status(ctx)
}

/** 原生 chroot 常驻进程 Provider（root 模式开启时的零损耗后端）。 */
object NativeChrootSubprocessProvider : SubprocessProvider {
    override val id = "native-chroot"
    override fun start(ctx: Context, script: String, logFile: File): Process =
        NativeChrootEnvironment.startDetached(ctx, script, logFile)
}

// ─────────────────────────────────────────────
//  能力键表（唯一真源）+ 当前实现的读取 + 热切换
// ─────────────────────────────────────────────

/**
 * 三个能力接缝的服务键 —— **全仓唯一真源**。
 *
 * 依据 docs/plugin-refactor/02-seams.md §6.1 的映射表（dsh 的 `interface Context { fs }` + declare module
 * → Kotlin 的 `object Seams { val Fs = ServiceKey<FsProvider>("fs") }`）。Kotlin 没有声明合并，
 * 名字与类型的对应关系只能手写一张表，所以这张表必须有且只有一份。
 *
 * 别在别的文件里再写一次 `ServiceKey<FsProvider>("fs")`。这不是风格问题：
 * [Services] 底下的注册表按 [ServiceKey.name]（**不是**按对象身份）判重与查找，第二个同名键会与第一个互相顶掉；
 * 而泛型在 JVM 上擦除，运行时只存 Any，用 A 键存进去、用同名 B 键取出来时类型检查根本兜不住。
 *
 * 需要「同一个服务多份实现」时**不要造多个键**，而应像 dsh 那样在服务内部做具名注册表（02-seams.md §2.2
 * 末尾那四种 `registerXxx(): () -> Unit` 形态）。本仓现成的例子就是 shell 接缝：键只有一个，
 * 「一个会话一个持久 shell」的分桶放在 `ptc/PersistentBashTools.kt` 的 `PersistentShellRegistry` 里。
 */
object Seams {
    val Fs = ServiceKey<FsProvider>("fs")
    val Shell = ServiceKey<ShellProvider>("shell")
    val Subprocess = ServiceKey<SubprocessProvider>("subprocess")
}

// ── 读：消费方统一写 `Seams.Fs.current` / `Seams.Shell.current` / `Seams.Subprocess.current` ──

/*
 * 这三个扩展属性是**唯一**的读取入口，消费方不要再自己写 `Services.get(Seams.X) ?: ...`：
 *
 *  1. 兜底策略将来一定会变。02-seams.md §3 要求按时机分四档（必需则明确报错 / 可选则功能消失 /
 *     危险类失败关闭），阶段二就要把这里改成「必需」那档。散在 14 个调用点各抄一遍 `?: LocalFsProvider`，
 *     改的时候必然漏掉几处，而漏掉的那几处不会报错 —— 会静默走默认后端，比编译失败难查十倍。
 *  2. 消费方关心的是「现在谁在干活」，不是「注册表里有没有人注册过」。这两件事在没人注册时长得不一样，
 *     而绝大多数调用点根本不该知道这个差别。
 *
 * ## 现在是**静默兜底**，这是暂时的（别把这里当许可，往上加更多静默降级）
 *
 * 取不到就返回内置实现，消费方永远不会拿到 null —— 与改造前「字段初始化就带默认实现」的行为逐项一致。
 * 之所以现在不改成抛错有个很实际的理由：内置实现（[LocalFsProvider] / [ProotShellProvider] /
 * [ProotSubprocessProvider]）是真正的产品后端，不是占位 Noop —— 现在抛错等于在「还没有任何插件能提供
 * 后端」的阶段直接把 App 打挂。等阶段二把「谁提供的」这层账接上（必需/可选/危险三档）再收紧。
 *
 * ## 为什么是「返回默认值」而不是「首次访问时把默认值 provide 进注册表」
 *
 * 后者会让默认实现**占住名字**：[Services.provide] 对同名重复是硬失败（刻意的），
 * 于是一个本该可被替换的默认值会变成「第一个提供方」，之后真正想提供 fs 的插件必须知道
 * 「要先 replace 而不是 provide」，还得知道它替换掉的是什么。保持注册表里**只有真正的提供方**，
 * 「谁也没提供」就继续等于「用内置默认实现」，语义干净。
 */

/**
 * 当前文件系统 Provider（未注册时用 [LocalFsProvider]，理由见上面那段注释）。
 *
 * ## 为什么返回的是 [SafBackedFsProvider] 而不是注册表里那个
 *
 * 「路径 → 访问目标」这件事被**两个不同的问题**共用：
 *
 *  1. 文件在哪儿（可以替换：插件接管、云盘、加密盘…）
 *  2. 用什么身份进去（**不可替换**：Android 的 SAF 授权是系统能力，只有一套）
 *
 * 插件能回答 1，回答不了 2 —— 它的协议里根本没有 DocumentFile 这个概念。
 * 真机后果：插件一接管 fs，用户通过 SAF 授权的目录**全部失效**，
 * 因为插件只会回 `FileTarget.FileRef`，那些目录在 App 沙箱视角下是不可读的普通路径。
 *
 * 所以这里包一层：内层（可能是插件）定「路径变成哪个路径」，
 * 外层（宿主）定「这个路径该不该改用 SAF 打开」。
 * 谁提供文件系统由插件决定，**「安卓的存储现实」由宿主兜底**，
 * 与 dsh 把 `ctx.fs` 和 `ctx.sandbox` 分成两件事是同一个道理。
 */
val ServiceKey<FsProvider>.current: FsProvider
    get() = SafBackedFsProvider(Services.get(this) ?: LocalFsProvider)

/** 当前 shell Provider：run_bash / proot_status / 终端 / 技能依赖安装实际用的那一个。 */
val ServiceKey<ShellProvider>.current: ShellProvider
    get() = Services.get(this) ?: ProotShellProvider

/** 当前子进程 Provider：run_bash_bg / async_task / bash_task_* 的承载者。 */
val ServiceKey<SubprocessProvider>.current: SubprocessProvider
    get() = Services.get(this) ?: ProotSubprocessProvider

// ─────────────────────────────────────────────
//  能力注册表（组合根）：只负责切换，不负责读
// ─────────────────────────────────────────────

/**
 * 能力接缝的组合根：消费方从这**切**执行世界，[Seams] 那边负责**读**当前实现。
 *
 * ## 它现在是什么
 *
 * 三个 `@Volatile var` 已换成进程级注册表 [Services] 上的 [Seams.Fs] / [Seams.Shell] / [Seams.Subprocess]
 * 三个类型化键（docs/plugin-refactor/README.md 阶段零第二行）。本 object 只剩「切换」这一个职责：
 * [selectBackend] / [resetShellToSelected] / [usePersistentShell]。读当前实现请用 [Seams] 那边
 * 的 `Seams.X.current` —— 读与写刻意分成两处，避免又长回「一个 object 既是注册表又是取用口」。
 *
 * 为什么非要从可变字段挪走：字段没有「谁提供的」这层账。两个提供方抢同一服务时是**静默后写覆盖**，
 * 表现成「插件 B 装上之后插件 A 的功能悄悄失效」，而不是一条明确的加载失败；也没有 disposer，
 * 卸载只能靠在每个调用点手写还原。注册表的「同名 provide 硬失败 + 返回 disposer」把这两件事变成机制。
 *
 * ## 热切换必须是原子的
 *
 * 改造前是「后赋值覆盖前一个」，shell 与 subprocess 两个 `@Volatile` 之间隔着可见窗口；
 * 而 [selectBackend] 每次 `run_bash` 都会被调一次，窗口命中率并不低 —— 命中的后果是一轮执行里
 * 前半段跑在原后端、后半段跑在新后端（例如 fs 看不出差别，shell 却换了世界）。
 *
 * 现在保证到什么程度（分两层说清，别把第二层当成第一层）：
 *
 *  1. **单把键：没有空窗。** [Services.replace] 是「摘旧 + 注册新」的单次事务（内部一把专锁），
 *     读者要么看到完整的旧实现、要么看到完整的新实现，不存在「已摘未注册」的 null 窗口
 *     （02-seams.md §5.1 的 `AdapterRegistrationHandle.replace`：「Swap … in one synchronous section,
 *     so no observer can see the registry between the release and the re-registration」）。
 *  2. **两把键之间：写入者串行，但不给读者做跨键快照。** [switchLock] 只圈住写入，
 *     并发两次 [selectBackend] 不会互相拆台（不会出现「A 换了 shell、B 换了 subprocess」）；
 *     但读路径无锁，理论上一次 `selectBackend` 期间刚好插进来的读者可能读到「shell 已是新的、
 *     subprocess 还是旧的」。
 *     为什么不为了这点去让读者进锁：现有消费点全是「先 [selectBackend]，紧接着只用其中一个」
 *     （run_bash 只用 shell，run_bash_bg / async_task / gradle_build 只用 subprocess），
 *     而 shell 与 subprocess 属于两条互不相干的执行链 —— 半生效的组合不会让任何一条链路
 *     自己前后不一致。反之若给读路径加锁，等于把模型调用链上的高频读卷进写锁竞争，
 *     换来的只是「组合快照」这个当前没有人需要的性质。
 *     将来真出现「一次执行里同时要 shell 和 subprocess」的消费方，再在门面上加一个
 *     `suspend fun <R> withBackends(block: ...)` 在锁内取一对给出去，而不是把锁加到读路径上。
 */
object CapabilityRegistry {

    /**
     * 串行化「成对切换 shell + subprocess」的专锁。
     *
     * 用独立锁对象而不是 `@Synchronized`（那等于锁住整个 object，读路径也会被卷进竞争）：
     * 这里只需要串行化写入，读路径必须保持无锁。
     */
    private val switchLock = Any()

    /** 按 root 状态选定的「默认」后端组合，供退出持久模式时切回（无需 Context）。 */
    private data class BackendChoice(
        val shell: ShellProvider,
        val subprocess: SubprocessProvider,
    )

    // 注意 selected 不是「当前实现」：当前实现在注册表里，这里只记「该切回哪一个」。
    @Volatile
    private var selected = BackendChoice(ProotShellProvider, ProotSubprocessProvider)

    /**
     * 此刻**接管了 shell 键的插件 id**；null = 没人接管，shell 归宿主自己管。
     *
     * ## 为什么需要这个标记（不修就是插件 shell 完全无效）
     *
     * [selectBackend] 在每一次 `executeBash` 开头都会被调用（BuildTools / AsyncTaskTools /
     * BashTaskManager 同样），而它**无条件** `Services.replace(Seams.Shell, proot)`。
     * 插件刚装上的 shell 后端会在第一次调用它的那一刻被换回 PRoot —— 表现为
     * 「插件已启用、provides 也是 ACTIVE，命令却始终跑在本机」，且没有任何日志。
     *
     * 标记挂在门面上而不是让 provides 自己写注册表，原因与 [usePersistentShell] 相同：
     * 「谁有权换 shell」必须收敛到一处，否则两条互不知情的写入路径共用的 [switchLock]
     * 就不再能保证组合一致。
     */
    @Volatile
    private var pluginShellOwner: String? = null

    /** 某插件接管了 shell 键。重复调用幂等（同一个 id 覆盖同一次接管）。 */
    fun takeOverShellByPlugin(pluginId: String, provider: ShellProvider): () -> Unit {
        synchronized(switchLock) {
            pluginShellOwner = pluginId
            Services.replace(Seams.Shell, provider)
        }
        // 撤销时**只撤自己那一代**：期间可能已有另一个插件接管，
        // 无条件清空会让后来者的接管失效（又是「禁用 A 把 B 也关了」）。
        return {
            synchronized(switchLock) {
                if (pluginShellOwner == pluginId) {
                    pluginShellOwner = null
                    Services.replace(Seams.Shell, selected.shell)
                }
            }
        }
    }

    /** 当前是否由插件接管 shell（诊断 / UI 用）。 */
    fun shellOwnerPlugin(): String? = pluginShellOwner

    /**
     * 此刻接管了 subprocess 键的插件 id；null = 宿主自己管。
     *
     * 与 [pluginShellOwner] 同一个问题：AsyncTaskTools / BashTaskManager / BuildTools
     * 每次启动后台任务前都会调 [selectBackend]，那里无条件 replace 会把插件后端顶掉。
     * 两个键分开记，是因为它们可以被**不同插件**接管（一个换 shell、一个换后台进程）。
     */
    @Volatile
    private var pluginSubprocessOwner: String? = null

    /** 某插件接管了 subprocess 键。返回的撤销只撤自己那一代。 */
    fun takeOverSubprocessByPlugin(pluginId: String, provider: SubprocessProvider): () -> Unit {
        synchronized(switchLock) {
            pluginSubprocessOwner = pluginId
            Services.replace(Seams.Subprocess, provider)
        }
        return {
            synchronized(switchLock) {
                if (pluginSubprocessOwner == pluginId) {
                    pluginSubprocessOwner = null
                    Services.replace(Seams.Subprocess, selected.subprocess)
                }
            }
        }
    }

    /** 当前是否由插件接管 subprocess（诊断 / UI 用）。 */
    fun subprocessOwnerPlugin(): String? = pluginSubprocessOwner

    /**
     * 按 root 模式 + su 可用性挑选 shell/subprocess 后端，并**立刻切过去**。
     * root 模式且 su 可拿到 uid=0 → 原生 chroot（零损耗）；否则退回 PRoot。
     * 幂等且廉价（[HostSu.verifySu] 有失败缓存，不会反复弹授权窗）。
     *
     * **它会覆盖持久模式**：调用方（BuildTools / AsyncTaskTools / BashTaskManager / SettingsFragment）要的
     * 正是「这次执行按当前 root 状态走一次性后端」，所以这里必须把 shell 也切回 selected，
     * 不能因为「持久 shell 正在生效」就跳过 —— 否则 root 模式开关对持久模式不生效。
     * 需要重新进入持久模式的调用方（PresetRuntime）会紧接着跑一次 `PersistentShellRegistry.activate()`。
     */
    fun selectBackend(ctx: Context) {
        // 插件正在接管时**不动它**：这里原本无条件 replace(proot)，
        // 会把插件的后端在第一次调用它的那一刻顶掉（命令静默跑回本机，且无日志）。
        //
        // shell 与 subprocess 两个键**分开判**：它们可以被不同插件接管
        // （一个换执行世界、一个换后台进程），共用一个标记会让先接管的那个把另一个也锁住。
        if (pluginShellOwner != null || pluginSubprocessOwner != null) {
            val nativeOwned = HostSu.isRootModeEnabled(ctx) && HostSu.verifySu()
            if (pluginShellOwner == null) {
                Services.replace(
                    Seams.Shell,
                    if (nativeOwned) NativeChrootShellProvider else ProotShellProvider,
                )
            }
            if (pluginSubprocessOwner == null) {
                Services.replace(
                    Seams.Subprocess,
                    if (nativeOwned) NativeChrootSubprocessProvider else ProotSubprocessProvider,
                )
            }
            return
        }
        val native = HostSu.isRootModeEnabled(ctx) && HostSu.verifySu()
        // 新实现先构造好再进锁：构造若失败，注册表不该被留在「撤了旧的、还没装新的」状态。
        val next = BackendChoice(
            shell = if (native) NativeChrootShellProvider else ProotShellProvider,
            subprocess = if (native) NativeChrootSubprocessProvider else ProotSubprocessProvider,
        )
        synchronized(switchLock) {
            selected = next
            Services.replace(Seams.Shell, next.shell)
            Services.replace(Seams.Subprocess, next.subprocess)
        }
    }

    /**
     * 退出持久模式时，把 shell 接缝切回当前选定的（proot / 原生）后端。
     *
     * 与 [selectBackend] 的差别只在「不重新判定 root」：退出持久模式不该去碰 su（那是会弹授权窗的）。
     * 只换 shell、不动 subprocess —— 持久模式本来就只接管 shell（见 `ptc/PersistentBashTools.kt` 里
     * [com.mcp.ptc.SessionScopedPersistentShell] 的类注释：接缝是进程级单值，持久实现自己按会话分发，
     * subprocess 那条链路完全不受它影响）。**别顺手把 subprocess 也重置一遍**：那会把正在跑的
     * 后台任务后端从它脚下换掉。
     */
    fun resetShellToSelected() {
        synchronized(switchLock) {
            Services.replace(Seams.Shell, selected.shell)
        }
    }

    /**
     * 把 shell 接缝切到「按会话分发」的持久实现（进入极简 / PTC 预设时由
     * `ptc/PersistentBashTools.kt` 的 `PersistentShellRegistry.activate()` 调用）。
     *
     * 为什么这个动作也要在门面上留一个方法，而不是让调用方直接 `Services.replace(Seams.Shell, x)`：
     * 「谁有权换 shell」这件事必须收敛到一处。放开之后会出现两条互不知情的写入路径，
     * 而它们共用 [switchLock] 才能保证「shell 与 subprocess 不会一新一旧地被读走」——
     * 绕过门面的写入不进这把锁，原子性就漏了。
     *
     * 注意它**不动** [selected]：持久模式只是临时借用 shell 键，退出时 [resetShellToSelected]
     * 还要能切回进入之前按 root 状态选定的那个后端。把 selected 一起改掉的话，
     * 退出持久模式会退到一个「持久实现自己」（等于没退出）。
     *
     * 传入的实现必须是**已经构造好的单例**（现在就是 `SessionScopedPersistentShell` 这个 object）：
     * 换实现这一步不该包含任何有副作用的构造，否则失败会落在「旧的已摘、新的没上」的窗口里。
     */
    fun usePersistentShell(provider: ShellProvider) {
        synchronized(switchLock) {
            Services.replace(Seams.Shell, provider)
        }
    }
}
