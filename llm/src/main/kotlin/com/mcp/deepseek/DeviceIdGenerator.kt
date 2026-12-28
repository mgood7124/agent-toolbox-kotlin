package com.mcp.deepseek

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 本地生成 DeepSeek 登录所需的 `device_id`（APK 内 `Lds2.a/b` 的等价实现）。
 *
 * 逆向依据：`/storage/emulated/0/Work/deepseek_device_id/`（DeepSeek Android device_id 生成算法逆向文档）
 * ```
 * plain     = android_id + "_" + BRAND
 * key       = MD5("com.deepseek.chat")          // 16 字节 → AES-128
 * iv        = 16 字节全 0
 * device_id = Base64( AES/CBC/PKCS5Padding(plain) )   // NO_WRAP，44 字符
 * ```
 *
 * **为什么用这个算法，而不是数美（iShumei）那一套**：
 *   - 官方客户端里有 `should_use_sm_device_id` 开关：true 走数美 SDK（联网向
 *     smp.na6.bdyrisk.com 换取密文，抓包里的 device_id 即 144 字符）；false 时降级到
 *     本算法（`Lds2.b()`）。逆向文档 §6.4 与 §8.2 实测表明：**两条路径服务端都接受**。
 *   - 此前这里复刻的是数美 token 的「外壳」（外层 JSON + zlib 内层指纹 + RSA-OAEP 包装
 *     AES 密钥），指纹字段全是凭空捏造，还内置了一把数美 RSA 公钥；产出 1400+ 字符，
 *     却要靠「服务端只做结构校验」这类无法验证的假设站得住脚。而 Lds2 是官方客户端里
 *     真实存在、可逐行复现的分支：没有外部依赖、没有硬编码密钥、没有猜测成分。
 *   - 两条路径产出都被服务端放行（本地实测均返回 biz_code=0，见下），故取更简单、
 *     更可验证的一条。
 *
 * **身份种子是设备固有的**：`android_id + "_" + BRAND` 二者都跨冷启动稳定，不需要
 * 另外持久化；官方 `Lds2.b()` 同样是每次实时读取（见逆向文档 §5.2，类里只缓存结果字符串）。
 * 注意 android_id 自 Android 8 起按「应用签名密钥 + 用户 + 设备」作用域，因此换签名重装
 * 会得到新值——与官方客户端行为一致。
 */
object DeviceIdGenerator {

    /**
     * 被伪装的目标客户端包名。
     *
     * 它是 MD5 的 salt，APK 里取自 `Context.getPackageName()`——官方客户端取到的正是
     * 这个值。本应用实际是 com.mcp，也必须填 com.deepseek.chat：salt 不同则密钥不同，
     * 服务端按 MD5(包名) 解密将直接失败。
     */
    private const val APP_PACKAGE = "com.deepseek.chat"

    /**
     * 生成 device_id。
     *
     * @param androidId   `Settings.Secure.ANDROID_ID`（16 位 hex 字符串）
     * @param brand       `Build.BRAND` 原值，如 "Xiaomi"（官方客户端不做大小写/规范化处理）
     * @param packageName salt，即被伪装客户端的包名
     * @return 44 字符 base64；android_id 缺失或加密不可用时返回 ""，由调用方给出提示
     *         （对齐官方行为：`Lds2.b()` 取不到 android_id 时同样返回空串）
     */
    fun generate(androidId: String, brand: String, packageName: String = APP_PACKAGE): String {
        if (androidId.isEmpty()) return ""
        return try {
            val plain = androidId + "_" + brand

            // key = MD5(packageName)：16 字节，故实际是 AES-128
            val key = MessageDigest.getInstance("MD5")
                .digest(packageName.toByteArray(StandardCharsets.UTF_8))

            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                IvParameterSpec(ByteArray(16))    // IV 全 0，与 APK 一致
            )

            Base64.encodeToString(
                cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8)),
                Base64.NO_WRAP
            )
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * 从 Context 一键生成（等价 `Lds2.b()`：读 android_id + Build.BRAND + 包名）。
     *
     * `Build.BRAND` 在本地 JVM 单测里为 null、`Settings.Secure` 也不可用，故整体 try 兜底；
     * 真机上两者恒有值。
     */
    fun fromContext(context: Context): String = try {
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        ).orEmpty()
        generate(androidId, Build.BRAND.orEmpty())
    } catch (e: Exception) {
        ""
    }

    // ═══════════════════════════════════════════════════════════════
    //  运行期缓存：供请求头 x-device-id / x-device-model 使用
    // ═══════════════════════════════════════════════════════════════

    /**
     * 抓包实证（DeepSeek Android 2.7.5，proxypin_export_2026-11-10.har 完整聊天流，
     * 5 条 API 全部带齐）：
     *   - `x-device-model` = Build.MODEL（如 "2505DPN6DC"）——**每个请求**都带；
     *   - `x-device-id`    = 本类产出的 44 字符密文（android_id + "_" + BRAND 的 AES）——
     *     **每个请求都带**（chat_session/create、create_pow_challenge、chat/completion、
     *     stop_stream、history_messages 5/5 实证）。11-09 抓包后段的缺失属该设备
     *     当时的异常态（设备信息未就绪），不作为门控规则。
     * 注意它们与登录 / completion body 里的数美 `device_id` / `shumei_device_id`
     * **不是同一物**：后者是数美 SDK 指纹（约 89 字符，取自官方 App prefs，见
     * [OfficialAppData.smDeviceId]）。
     */
    @Volatile private var appContext: Context? = null
    @Volatile private var cachedId: String = ""
    @Volatile private var cachedModel: String = ""

    /**
     * 绑定 Application Context 并预热缓存。幂等。
     * 由 [AuthPrefs] 构造时调用，使 [get] / [deviceModel] 能在无 Context 的
     * 请求头填充路径（DeepSeekApi.applyClientHeaders）直接使用。
     */
    @Synchronized
    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (cachedId.isEmpty()) cachedId = fromContext(ctx)
        if (cachedModel.isEmpty()) cachedModel = readModel()
    }

    /** 请求头 `x-device-id` 的值：本地算法产出的 44 字符密文；未 [init] 时返回 ""。 */
    @Synchronized
    fun get(): String {
        if (cachedId.isEmpty()) {
            val ctx = appContext ?: return ""
            cachedId = fromContext(ctx)
        }
        return cachedId
    }

    /** 请求头 `x-device-model` 的值：设备型号，对齐官方客户端的 Build.MODEL。 */
    fun deviceModel(): String {
        if (cachedModel.isEmpty()) cachedModel = readModel()
        return cachedModel
    }

    /** 读 Build.MODEL 并去掉逗号（HTTP 头值不允许裸逗号引发歧义）。失败返回 ""。 */
    private fun readModel(): String = try {
        Build.MODEL.orEmpty().replace(",", "")
    } catch (e: Exception) {
        ""
    }
}
