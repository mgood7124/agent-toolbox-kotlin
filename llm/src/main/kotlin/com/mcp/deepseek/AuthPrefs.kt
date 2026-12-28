package com.mcp.deepseek

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.mcp.core.llm.BackendType
import com.mcp.persona.PersonaProfile
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 登录态持久化（EncryptedSharedPreferences + Android Keystore AES-256-GCM）。
 *
 * Token 和手机号加密存储，rooted 设备或 ADB backup 无法直接读取明文。
 * 自动迁移策略：首次初始化时检测旧版明文文件，若存在则自动迁移并清除旧明文。
 * 容错策略：Keystore 初始化失败（极少情况）时降级为明文存储并记录日志。
 */
class AuthPrefs(context: Context) {

    private val appContext = context.applicationContext

    private val sp: SharedPreferences = sharedPrefs(appContext)

    // 绑定 Rangers 设备标识持久化与 device_id / device_model 预热。
    // 口径更新（2.7.5 抓包）：x-rangers-id 官方已恒发空串（不再上报 bd_did），
    // 请求路径不再取 RangersId 值；但持久化保留，设备类端点与未来回滚仍有据可查。
    // DeviceIdGenerator 仍由每个请求的 x-device-model 头与设备类端点的
    // x-device-id 头使用（见 DeepSeekApi.applyClientHeaders），需要 Context 且跨请求稳定。
    init {
        RangersId.init(appContext)
        DeviceIdGenerator.init(appContext)
        // 后台预热：读官方 App 的数美 device_id（需 su，故不阻塞构造）。
        OfficialAppData.preloadAsync()
        migrateLegacyTtsApiKey()
    }

    /**
     * 一次性迁移：把语音合成旧的独立 Key（audio_tts_api_key）并进共用键。
     *
     * 为什么合并：语音合成与联网工具打的是同一个 api.deepseek.com 工具接口，用的是同一把
     * sk-...。两份 Key 并存时，用户在其中一处改了、另一处还是旧值，表现为「明明填了却报缺 Key」。
     *
     * 只在共用键为空时回填——用户若已在联网面板填过新 Key，旧值一律丢弃，不让它反向覆盖。
     * 迁移后立刻清掉旧键，这样「哪份才是新值」不再有第二种可能（单一事实源）。
     */
    private fun migrateLegacyTtsApiKey() {
        runCatching {
            val legacy = sp.getString(KEY_AUDIO_TTS_API_KEY_LEGACY, "")?.trim().orEmpty()
            if (legacy.isEmpty()) return@runCatching
            val current = sp.getString(KEY_DS_API_KEY, "")?.trim().orEmpty()
            val ed = sp.edit()
            if (current.isEmpty()) ed.putString(KEY_DS_API_KEY, legacy)
            ed.remove(KEY_AUDIO_TTS_API_KEY_LEGACY)
            ed.apply()
        }
    }

    /**
     * 取进程内唯一的一份 SharedPreferences，首次调用时构建。
     *
     * 为什么必须复用：MasterKey.Builder().build() + EncryptedSharedPreferences.create()
     * 每次都要走 Android Keystore（AES-256-GCM 主密钥），单次开销几十到上百毫秒，且**全在
     * 主线程**。而启动路径上 AuthPrefs 会被构造多次——SessionFragment、SettingsFragment、
     * ToolsFragment 各一次，PresetPrefs 每个调用点再各一次——此前每次都重建一份，
     * 累计起来就是「进入主窗口卡一下」的主要来源。
     *
     * SharedPreferences 本身线程安全，复用无副作用；Keystore 降级为明文的结果同样缓存，
     * 避免每个实例重复尝试一次注定失败的初始化。
     */
    private fun sharedPrefs(ctx: Context): SharedPreferences =
        cachedPrefs ?: synchronized(PREFS_LOCK) {
            cachedPrefs ?: buildEncryptedPrefs(ctx).also { cachedPrefs = it }
        }

    private fun buildEncryptedPrefs(ctx: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            val enc = EncryptedSharedPreferences.create(
                ctx,
                ENCRYPTED_FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            migratePlaintext(enc)
            enc
        } catch (e: Exception) {
            // Keystore 异常（设备重置后密钥失效等极少情况）→ 降级为明文存储，保证登录流程不崩溃
            Log.e("AuthPrefs", "Keystore 初始化失败，降级为明文存储（${e.message}\uff09", e)
            ctx.getSharedPreferences(LEGACY_FILE, Context.MODE_PRIVATE)
        }
    }

    /**
     * 将旧版明文 SharedPreferences 中的 token/mobile 迁移到加密存储，然后清除旧明文字段。
     * 异幂操作：已存在加密存储的字段不覆盖。
     */
    private fun migratePlaintext(enc: SharedPreferences) {
        val old = appContext.getSharedPreferences(LEGACY_FILE, Context.MODE_PRIVATE)
        val oldToken  = old.getString(KEY_TOKEN,  null)
        val oldMobile = old.getString(KEY_MOBILE, null)
        if (oldToken.isNullOrEmpty() && oldMobile.isNullOrEmpty()) return

        enc.edit().apply {
            if (!oldToken.isNullOrEmpty()  && enc.getString(KEY_TOKEN,  null).isNullOrEmpty()) putString(KEY_TOKEN,  oldToken)
            if (!oldMobile.isNullOrEmpty() && enc.getString(KEY_MOBILE, null).isNullOrEmpty()) putString(KEY_MOBILE, oldMobile)
        }.apply()

        // 仅清除敏感字段（保留文件以免系统对象异常）
        old.edit().remove(KEY_TOKEN).remove(KEY_MOBILE).apply()
        Log.i("AuthPrefs", "token/mobile 已从明文迁移到 Keystore 加密存储")
    }

    fun isLoggedIn(): Boolean = !getToken().isNullOrEmpty()

    fun getToken(): String? {
        val t = sp.getString(KEY_TOKEN, null)
        return if (t.isNullOrEmpty()) null else t
    }

    fun saveToken(token: String) {
        sp.edit().putString(KEY_TOKEN, token).apply()
    }

    fun clearToken() {
        sp.edit().remove(KEY_TOKEN).apply()
    }

    /**
     * 登录态失效的**通知通道**。
     *
     * 为什么需要它：token 过期是在 `/v1` 网关那条链路上被发现的（上游回
     * `Authorization Failed (invalid token)`），而网关跑在后台线程、拿不到 Activity，
     * 没法直接弹登录页。此前只有「新建会话」那一处会 clearToken + showLogin，
     * 网关这边清完 token 就没了下文 —— 用户看到的是 500 错误，界面还停在聊天窗口，
     * 点重试还是同一个过期 token，永远撞同样的错。
     *
     * 这里只做一件事：把「登录态失效」这件事广播出去，由 UI 层订阅并切回登录页。
     * 用回调而非 LiveData，是因为 llm 模块不依赖 androidx.lifecycle。
     */
    fun notifyAuthExpired() {
        val cb = onAuthExpired
        if (cb != null) {
            runCatching { cb() }
        }
    }

    // ═══════════════════════════════════════════
    //  首次运行初始化向导
    // ═══════════════════════════════════════════

    /**
     * 初始化向导是否已完成。
     *
     * 未完成时 SetupActivity 作为启动页挡住主界面：新装的 App 还没有后端选择、
     * 也没有任何凭据，直接进主界面只会看到一个空会话列表，无从下手。
     */
    fun isSetupCompleted(): Boolean = sp.getBoolean(KEY_SETUP_COMPLETED, false)

    fun setSetupCompleted(done: Boolean) {
        sp.edit().putBoolean(KEY_SETUP_COMPLETED, done).apply()
    }

    /**
     * 是否已确认免责声明（研究用途许可证）。
     *
     * 首次选择 DeepSeek 逆向后端时强制阅读到底并确认；确认一次后永久生效，
     * 之后在引导页或设置页再切到 DeepSeek 都不再弹出。
     */
    fun isDisclaimerAcknowledged(): Boolean = sp.getBoolean(KEY_DISCLAIMER_ACK, false)

    fun setDisclaimerAcknowledged(ack: Boolean) {
        sp.edit().putBoolean(KEY_DISCLAIMER_ACK, ack).apply()
    }

    fun getMobile(): String? = sp.getString(KEY_MOBILE, null)

    fun saveMobile(mobile: String) {
        sp.edit().putString(KEY_MOBILE, mobile).apply()
    }

    // ═══════════════════════════════════════════
    //  手动 device_id（登录风控兜底）
    // ═══════════════════════════════════════════

    /**
     * 用户手动填写的 device_id（登录 body 的 device_id 字段）。
     *
     * 为什么需要它：DeepSeek 登录风控要求 device_id 来自数美 SDK（SmAntiFraud.getDeviceId()），
     * 本地 Lex2 算法生成的 44 字符 device_id 会被服务端判为 RISK_DEVICE_DETECTED（biz_code=11）。
     * 在无法集成数美 SDK 时，允许用户把抓包到的真实 device_id 粘进来作为兜底。
     *
     * 非空时登录优先使用它，不再走本地生成。
     */
    fun getManualDeviceId(): String = sp.getString(KEY_MANUAL_DEVICE_ID, "") ?: ""

    fun saveManualDeviceId(id: String) {
        sp.edit().putString(KEY_MANUAL_DEVICE_ID, id.trim()).apply()
    }

    fun clearManualDeviceId() {
        sp.edit().remove(KEY_MANUAL_DEVICE_ID).apply()
    }

    /**
     * 解析登录要提交的 body.device_id。
     *
     * 优先级：手动填入 > 官方 App 的数美指纹（root 读取）> 本地 Lds2 算法。
     *
     * 为什么这样排：官方 2.5.2 提交的是数美 SDK 产出的 89 字符密文，本地算法（44 字符）
     * 会被服务端以 RISK_DEVICE_DETECTED 拒绝；手动值给用户留最后一层兜底。
     *
     * **注意：读官方 App 数据会走 su，必须在后台线程调用。**
     */
    fun resolveDeviceId(manual: String): String {
        val m = manual.trim()
        if (m.isNotEmpty()) {
            saveManualDeviceId(m)
            return m
        }
        OfficialAppData.awaitLoaded(3000)
        OfficialAppData.smDeviceId().takeIf { it.isNotEmpty() }?.let { return it }
        return runCatching { DeviceIdGenerator.fromContext(appContext) }.getOrNull() ?: ""
    }

    // ═══════════════════════════════════════════
    //  LLM 后端选择与 OpenAI 兼容协议配置
    // ═══════════════════════════════════════════

    /** 当前选中的 LLM 后端（默认 DeepSeek 逆向协议）。 */
    // ═══════════════════════════════════════════
    //  LiteRT 本地模型后端配置
    // ═══════════════════════════════════════════
    
    /** .litertlm 模型文件绝对路径；空串表示未导入。 */
    /**
     * 工具调用协议风格偏好。
     *
     * 取值："line"（中文四行）/ "xml"（DSML 标签）/ "json"（name+arguments 的 JSON）/
     * ""（未设置，跟随预设）。仅对**文本协议**后端有意义（DeepSeek 逆向 / Web 自动化）。
     * 协议风格与预设正交：极简/PTC 预设都能被本偏好覆盖（历史上曾有「受限预设锁 XML」，已移除）。
     */
    fun getProtocolStylePref(): String =
        sp.getString(KEY_PROTOCOL_STYLE, "") ?: ""

    fun setProtocolStylePref(v: String) {
        sp.edit().putString(KEY_PROTOCOL_STYLE, v.trim().lowercase()).apply()
    }

    /**
     * 设置页自定义系统提示词 / Agent.md（**全局人设**，与预设正交）。
     *
     * 空串视为「未设置」：`SystemPromptComposer` 会回退到预设覆盖或 assets 模板，
     * 不会往 system 里塞一段空白。写入只落本地加密偏好；运行时由 SettingsFragment
     * 同步进 core 的 `PresetPromptOverride.setCustomPrompts`（core 不依赖 Android）。
     *
     * 自定义文本不 trim：提示词里的缩进、空行、代码围栏都是内容，去掉会改变模型看到的东西。
     */
    fun getCustomSystemPrompt(): String = sp.getString(KEY_CUSTOM_SYSTEM_PROMPT, "") ?: ""

    fun saveCustomSystemPrompt(v: String) {
        sp.edit().putString(KEY_CUSTOM_SYSTEM_PROMPT, v).apply()
    }

    fun getCustomAgentMd(): String = sp.getString(KEY_CUSTOM_AGENT_MD, "") ?: ""

    fun saveCustomAgentMd(v: String) {
        sp.edit().putString(KEY_CUSTOM_AGENT_MD, v).apply()
    }

    fun getCustomCallStyle(): String = sp.getString(KEY_CUSTOM_CALL_STYLE, "") ?: ""

    fun saveCustomCallStyle(v: String) {
        sp.edit().putString(KEY_CUSTOM_CALL_STYLE, v).apply()
    }

    fun getCustomToolList(): String = sp.getString(KEY_CUSTOM_TOOL_LIST, "") ?: ""

    fun saveCustomToolList(v: String) {
        sp.edit().putString(KEY_CUSTOM_TOOL_LIST, v).apply()
    }

    fun getCustomToolParser(): String = sp.getString(KEY_CUSTOM_TOOL_PARSER, "") ?: ""

    fun saveCustomToolParser(v: String) {
        sp.edit().putString(KEY_CUSTOM_TOOL_PARSER, v).apply()
    }

    // ═════════════════════════════════════════
    //  人设档案（多档案集合，与运行模式预设解耦）
    // ═════════════════════════════════════════

    /** 全部人设档案。首次访问完成「旧单份自定义人设 4 键 → 一份默认人设档案」的迁移。 */
    fun getPersonaProfiles(): List<PersonaProfile> = personaProfiles()

    /** 当前激活的人设档案 id（null = 未选，回落到无自定义 / assets 模板）。 */
    fun getActivePersonaId(): String? = sp.getString(KEY_PERSONA_ACTIVE_ID, null)

    /**
     * 切换激活档案。传 null 等于「不使用人设」（回落到无自定义）。
     *
     * 同步落盘：切档是用户明确的一次选择，异步 apply 在进程被杀时会退回旧档，
     * 用户下次打开发现「切的档没生效」。
     */
    fun setActivePersonaId(id: String?) {
        sp.edit().putString(KEY_PERSONA_ACTIVE_ID, id).commit()
    }

    /** 新增或更新一份档案（按 id 匹配）。 */
    fun upsertPersonaProfile(p: PersonaProfile) {
        val list = personaProfiles().toMutableList()
        val idx = list.indexOfFirst { it.id == p.id }
        if (idx >= 0) list[idx] = p else list.add(p)
        savePersonaProfiles(list)
        if (sp.getString(KEY_PERSONA_ACTIVE_ID, null) == null) {
            sp.edit().putString(KEY_PERSONA_ACTIVE_ID, p.id).commit()
        }
    }

    /** 删除一份档案；删的是激活档案时自动切到列表第一份（或 null）。 */
    fun deletePersonaProfile(id: String) {
        val list = personaProfiles().filter { it.id != id }.toMutableList()
        savePersonaProfiles(list)
        if (sp.getString(KEY_PERSONA_ACTIVE_ID, null) == id) {
            sp.edit().putString(KEY_PERSONA_ACTIVE_ID, list.firstOrNull()?.id).commit()
        }
    }

    /** 新建一份空白档案（名称独立，避免与已有档案重名混淆）。
     * @param systemPrompt 系统提示词默认值（非空则预填当前真实值）
     * @param agentMd     Agent.md 默认值（非空则预填当前真实值）
     * @param callStyle   调用方式默认值（非空则预填，避免用户无从下手）
     * @param toolList    工具列表形式默认值（非空则预填）
     * @param toolParser  工具解析器默认值（非空则预填）
     */
    fun createPersonaProfile(
        name: String,
        systemPrompt: String = "",
        agentMd: String = "",
        callStyle: String = "",
        toolList: String = "",
        toolParser: String = "",
        /** 用户追加上下文默认值；空 = 新建时不预填（这段是用户自己写的背景，没有「当前真实值」可抄）。 */
        userContext: String = "",
    ): PersonaProfile {
        val p = PersonaProfile(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "新人设" },
            systemPrompt = systemPrompt,
            agentMd = agentMd,
            callStyle = callStyle,
            toolList = toolList,
            toolParser = toolParser,
            userContext = userContext,
        )
        upsertPersonaProfile(p)
        return p
    }

    /** 恢复默认：清掉所有人设、重建一份空白「默认人设」并激活（回落到 assets 模板）。
     * @param systemPrompt 系统提示词默认值（非空则预填当前真实值）
     * @param agentMd     Agent.md 默认值（非空则预填当前真实值）
     * @param callStyle   调用方式默认值（非空则预填）
     * @param toolList    工具列表形式默认值（非空则预填）
     * @param toolParser  工具解析器默认值（非空则预填）
     */
    fun resetPersonaProfiles(
        systemPrompt: String = "",
        agentMd: String = "",
        callStyle: String = "",
        toolList: String = "",
        toolParser: String = "",
    ): PersonaProfile {
        val p = PersonaProfile(
            id = UUID.randomUUID().toString(),
            name = "默认人设",
            systemPrompt = systemPrompt,
            agentMd = agentMd,
            callStyle = callStyle,
            toolList = toolList,
            toolParser = toolParser,
        )
        savePersonaProfiles(listOf(p))
        sp.edit().putString(KEY_PERSONA_ACTIVE_ID, p.id).commit()
        return p
    }

    private fun personaProfiles(): List<PersonaProfile> {
        // 判据是「键是否存在」：`contains` 为假才走迁移分支（见 WebAutomation 同名方法注释）。
        if (!sp.contains(KEY_PERSONA_PROFILES_JSON)) {
            // 首次：把旧的单份自定义人设键迁移成一份「默认人设」档案，保留用户既有内容。
            val legacy = PersonaProfile(
                id = UUID.randomUUID().toString(),
                name = "默认人设",
                systemPrompt = sp.getString(KEY_CUSTOM_SYSTEM_PROMPT, "") ?: "",
                agentMd = sp.getString(KEY_CUSTOM_AGENT_MD, "") ?: "",
                callStyle = sp.getString(KEY_CUSTOM_CALL_STYLE, "") ?: "",
                toolList = sp.getString(KEY_CUSTOM_TOOL_LIST, "") ?: "",
                toolParser = sp.getString(KEY_CUSTOM_TOOL_PARSER, "") ?: "",
            )
            // 迁移一次性：同步落盘（commit），否则进程被杀会重复迁移覆盖用户新建的档案。
            savePersonaProfilesSync(listOf(legacy))
            sp.edit().putString(KEY_PERSONA_ACTIVE_ID, legacy.id).commit()
            // 旧单份键使命结束：清空，避免 bootstrap 回落时再读到它们造成「删光人设却仍有内容」。
            sp.edit()
                .remove(KEY_CUSTOM_SYSTEM_PROMPT)
                .remove(KEY_CUSTOM_AGENT_MD)
                .remove(KEY_CUSTOM_CALL_STYLE)
                .remove(KEY_CUSTOM_TOOL_LIST)
                .remove(KEY_CUSTOM_TOOL_PARSER)
                .apply()
            return listOf(legacy)
        }
        val raw = sp.getString(KEY_PERSONA_PROFILES_JSON, null) ?: return emptyList()
        return runCatching { parsePersonaProfiles(raw) }.getOrDefault(emptyList())
    }

    private fun savePersonaProfiles(list: List<PersonaProfile>) {
        val arr = JSONArray()
        for (p in list) arr.put(personaToJson(p))
        sp.edit().putString(KEY_PERSONA_PROFILES_JSON, arr.toString()).apply()
    }

    /** 同步落盘版本，仅用于一次性迁移（commit 保证迁移后立刻读到、不重复迁移）。 */
    private fun savePersonaProfilesSync(list: List<PersonaProfile>) {
        val arr = JSONArray()
        for (p in list) arr.put(personaToJson(p))
        sp.edit().putString(KEY_PERSONA_PROFILES_JSON, arr.toString()).commit()
    }

    private fun personaToJson(p: PersonaProfile): JSONObject = JSONObject()
        .put("id", p.id)
        .put("name", p.name)
        .put("systemPrompt", p.systemPrompt)
        .put("agentMd", p.agentMd)
        .put("callStyle", p.callStyle)
        .put("toolList", p.toolList)
        .put("toolParser", p.toolParser)
        .put("userContext", p.userContext)

    /**
     * 一次性迁移（向后兼容）：旧版把「工具结果格式」段内联在 [PersonaProfile.callStyle] 里，
     * 读档时若发现 callStyle 仍含「### 工具结果格式」且 toolParser 为空，就把该段切出到
     * toolParser，避免组包时出现重复段。
     *
     * 注意 [PersonaProfile.toolParser] 现在的语义是「解析模板」：这里切出的是**自然语言**
     * 结果格式说明，不含占位符也不是 `regex:`，因此会被判为非模板，组包层按旧语义把它
     * 整体替换结果格式段——旧档案的行为因此在语义升级后原样保留，不会被当成解析规则。
     * 幂等：toolParser 一旦非空即不再切分。仅作用于内存解析结果，落盘在下次保存时自然归一。
     */
    private fun migratePersonaToolParser(p: PersonaProfile): PersonaProfile {
        if (p.toolParser.isNotBlank()) return p
        val marker = "### 工具结果格式"
        val idx = p.callStyle.indexOf(marker)
        if (idx < 0) return p
        val rest = p.callStyle.substring(idx)
        val demoIdx = rest.indexOf("### 演示")
        val (resultPart, callPart) = if (demoIdx >= 0) {
            rest.substring(0, demoIdx) to (p.callStyle.substring(0, idx) + rest.substring(demoIdx))
        } else {
            rest to p.callStyle.substring(0, idx)
        }
        return p.copy(
            callStyle = callPart.trimEnd(),
            toolParser = resultPart.trim(),
        )
    }

    private fun parsePersonaProfiles(raw: String): List<PersonaProfile> {
        val arr = JSONArray(raw)
        val out = ArrayList<PersonaProfile>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val p = PersonaProfile(
                id = o.optString("id", UUID.randomUUID().toString()),
                name = o.optString("name", "新人设"),
                systemPrompt = o.optString("systemPrompt", ""),
                agentMd = o.optString("agentMd", ""),
                callStyle = o.optString("callStyle", ""),
                toolList = o.optString("toolList", ""),
                toolParser = o.optString("toolParser", ""),
                // 老档案没有这个键 → optString 给空串 → 不注入，行为与升级前完全一致。
                userContext = o.optString("userContext", ""),
            )
            out.add(migratePersonaToolParser(p))
        }
        return out
    }

    fun getLiteRtModelPath(): String =
        sp.getString(KEY_LITERT_MODEL_PATH, "") ?: ""
    
    fun saveLiteRtModelPath(path: String) {
        sp.edit().putString(KEY_LITERT_MODEL_PATH, path.trim()).apply()
    }
    
    /** 算力档位名（CPU / GPU / NPU），存字符串便于向前兼容。 */
    fun getLiteRtBackend(): String =
        sp.getString(KEY_LITERT_BACKEND, "CPU") ?: "CPU"
    
    fun saveLiteRtBackend(name: String) {
        sp.edit().putString(KEY_LITERT_BACKEND, name.trim().uppercase()).apply()
    }
    
    fun getLiteRtTemperature(): Double =
        sp.getString(KEY_LITERT_TEMPERATURE, "0.7")?.toDoubleOrNull() ?: 0.7
    
    fun saveLiteRtTemperature(t: Double) {
        sp.edit().putString(KEY_LITERT_TEMPERATURE, t.toString()).apply()
    }
    
    fun getLiteRtTopK(): Int =
        sp.getString(KEY_LITERT_TOP_K, "40")?.toIntOrNull() ?: 40

    fun saveLiteRtTopK(v: Int) {
        sp.edit().putString(KEY_LITERT_TOP_K, v.toString()).apply()
    }
    
    /**
         * 工具调用去重开关（默认开）。
         *
         * 开启时，同一 tool_call id 只消费一次，防止站点/模型复读上一次的调用
         * 导致重复执行甚至死循环。但若后端生成的 id 不唯一（曾出现于 LiteRT），
         * 去重会误杀合法的新调用——此时可关掉。
         */
        fun isToolDedupEnabled(): Boolean =
            sp.getBoolean(KEY_TOOL_DEDUP_ENABLED, true)
    
        fun setToolDedupEnabled(v: Boolean) {
            sp.edit().putBoolean(KEY_TOOL_DEDUP_ENABLED, v).apply()
        }

        /**
         * 引擎上下文窗口（token）。
     *
     * LiteRT 未指定时默认仅 4096，稍长的 system 提示词会被拒。
     * Gemma 3n 原生支持 32K，默认给足；用户可在设置页调整。
     */
    fun getLiteRtMaxTokens(): Int =
        sp.getString(KEY_LITERT_MAX_TOKENS, "32768")?.toIntOrNull() ?: 32768
    
    /**
         * 最大输出（token）。LiteRT 的 maxNumTokens 是**总窗口**，
         * 输入 = 总窗口 − 输出。默认 4096，与项目其他后端的默认最大输出一致。
         */
        fun getLiteRtMaxOutput(): Int =
            sp.getString(KEY_LITERT_MAX_OUTPUT, "4096")?.toIntOrNull() ?: 4096
    
        fun saveLiteRtMaxOutput(v: Int) {
            sp.edit().putString(KEY_LITERT_MAX_OUTPUT, v.toString()).apply()
        }
    
        /** LiteRT 输入上限 = 总窗口 − 输出预留（下限 512，防止算成 0）。 */
        fun getLiteRtMaxInput(): Int =
            (getLiteRtMaxTokens() - getLiteRtMaxOutput()).coerceAtLeast(512)
    
        /** LiteRT 模型显示名：从路径取文件名，空则给通用名。 */
        fun getLiteRtModelLabel(): String {
            val path = getLiteRtModelPath()
            if (path.isBlank()) return "本地模型（未导入）"
            val name = path.substringAfterLast('/')
            return if (name.isBlank()) "本地模型" else "本地 · $name"
        }
    
        fun saveLiteRtMaxTokens(v: Int) {
        sp.edit().putString(KEY_LITERT_MAX_TOKENS, v.toString()).apply()
    }
    
    fun getLiteRtTopP(): Double =
        sp.getString(KEY_LITERT_TOP_P, "0.95")?.toDoubleOrNull() ?: 0.95

    fun saveLiteRtTopP(v: Double) {
        sp.edit().putString(KEY_LITERT_TOP_P, v.toString()).apply()
    }

    // ───────── MNN 本地模型后端 ─────────

    /** MNN 模型目录（内含 config.json 与权重文件）。 */
    /**
     * MNN 模型目录（内含 config.json 与权重文件）。
     *
     * 默认指向共享存储下的约定位置：MNN Chat 的模型在它自己的私有目录（0700），
     * 本 App 无权读取；把模型放到 /storage/emulated/0/Models 下两个 App 都能访问，
     * 既不占双份空间，也不依赖 root 改权限。
     */
    fun getMnnModelDir(): String =
        sp.getString(KEY_MNN_MODEL_DIR, DEFAULT_MNN_MODEL_DIR) ?: DEFAULT_MNN_MODEL_DIR

    fun saveMnnModelDir(dir: String) {
        sp.edit().putString(KEY_MNN_MODEL_DIR, dir.trim()).apply()
    }

    /** MNN 算力后端名（cpu / opencl），对应 config.json 的 backend_type。 */
    fun getMnnBackend(): String =
        sp.getString(KEY_MNN_BACKEND, "cpu") ?: "cpu"

    fun saveMnnBackend(name: String) {
        sp.edit().putString(KEY_MNN_BACKEND, name.trim().lowercase()).apply()
    }

    /** MNN 推理线程数。 */
    fun getMnnThreads(): Int =
        sp.getString(KEY_MNN_THREADS, "4")?.toIntOrNull() ?: 4

    fun saveMnnThreads(v: Int) {
        sp.edit().putString(KEY_MNN_THREADS, v.toString()).apply()
    }

    /** MNN 单轮最大生成 token 数。 */
    fun getMnnMaxOutput(): Int =
        sp.getString(KEY_MNN_MAX_OUTPUT, "4096")?.toIntOrNull() ?: 4096

    fun saveMnnMaxOutput(v: Int) {
        sp.edit().putString(KEY_MNN_MAX_OUTPUT, v.toString()).apply()
    }

    /** MNN 模型显示名：从目录取末级名，空则给通用名。 */
    fun getMnnModelLabel(): String {
        val dir = getMnnModelDir()
        if (dir.isBlank()) return "MNN 模型（未配置）"
        val name = dir.trimEnd('/').substringAfterLast('/')
        return if (name.isBlank()) "MNN 模型" else "MNN · $name"
    }
    
        fun getBackend(): BackendType {
        val s = sp.getString(KEY_BACKEND, null)
        return runCatching { BackendType.valueOf(s ?: "DEEPSEEK_REVERSE") }
            .getOrDefault(BackendType.DEEPSEEK_REVERSE)
    }

    fun setBackend(type: BackendType) {
        sp.edit().putString(KEY_BACKEND, type.name).apply()
    }

    /** OpenAI 兼容服务的 API Key（Ollama 等本地服务可留空）。 */
    fun getOpenAIApiKey(): String = activeProfile()?.apiKey ?: (sp.getString(KEY_OPENAI_API_KEY, "") ?: "")

    fun saveOpenAIApiKey(key: String) {
        sp.edit().putString(KEY_OPENAI_API_KEY, key).apply()
    }

    /** OpenAI 兼容服务基址，例如 "https://api.openai.com/v1" 或 "http://localhost:11434/v1"。 */
    fun getOpenAIBaseUrl(): String =
        activeProfile()?.baseUrl ?: (sp.getString(KEY_OPENAI_BASE_URL, DEFAULT_OPENAI_BASE_URL) ?: DEFAULT_OPENAI_BASE_URL)

    /**
     * Agent 运行参数所在的 SharedPreferences 文件名（与设置页 / ChatBridge 保持一致）。
     *
     * 注意：这些设置**不在**本类的加密 sp 里，而在 tab_bar_mode 这份普通 prefs 中。
     * 之前 OpenAIClient 内部硬编码 MAX_ATTEMPTS=3，就是因为它拿不到这份 prefs。
     */
    private fun agentPrefs(): SharedPreferences =
        appContext.getSharedPreferences("tab_bar_mode", android.content.Context.MODE_PRIVATE)

    /** 设置页「最大重试次数」原始值；缺省回退 [DEFAULT_AGENT_RETRY_MAX]。 */
    fun getAgentRetryMax(): Int =
        agentPrefs().getInt("retry_max", DEFAULT_AGENT_RETRY_MAX)

    /** 设置页「重试间隔(秒)」原始值；缺省回退 [DEFAULT_AGENT_RETRY_INTERVAL_SEC]。 */
    fun getAgentRetryIntervalSec(): Float =
        agentPrefs().getFloat("retry_interval_sec", DEFAULT_AGENT_RETRY_INTERVAL_SEC)

    /** 与设置页 / AgentRunLimits 的缺省值保持一致。 */
    private val DEFAULT_AGENT_RETRY_MAX = 3
    private val DEFAULT_AGENT_RETRY_INTERVAL_SEC = 3f

    fun saveOpenAIBaseUrl(url: String) {
        sp.edit().putString(KEY_OPENAI_BASE_URL, url).apply()
    }

    fun getOpenAIModel(): String =
        activeProfile()?.model ?: (sp.getString(KEY_OPENAI_MODEL, DEFAULT_OPENAI_MODEL) ?: DEFAULT_OPENAI_MODEL)

    fun saveOpenAIModel(model: String) {
        sp.edit().putString(KEY_OPENAI_MODEL, model).apply()
    }

    /**
     * 一次性写入 OpenAI 兼容三项配置（初始化向导用）。
     *
     * 必须**同时**写 legacy 键与 active profile：getOpenAIBaseUrl()/getOpenAIModel()
     * 优先读 profile，只写 legacy 会让「向导里填的」与「实际发请求用的」不一致；
     * 而 profile 尚不存在时要靠 legacy 键兜底（profiles() 会按它们建首份档案）。
     */
    fun saveOpenAIConfig(baseUrl: String, apiKey: String, model: String) {
        val b = baseUrl.trim().ifBlank { DEFAULT_OPENAI_BASE_URL }
        val k = apiKey.trim()
        val m = model.trim().ifBlank { DEFAULT_OPENAI_MODEL }
        sp.edit()
            .putString(KEY_OPENAI_BASE_URL, b)
            .putString(KEY_OPENAI_API_KEY, k)
            .putString(KEY_OPENAI_MODEL, m)
            .apply()
        profiles()   // 确保至少存在一份档案（不存在时按上面的 legacy 值创建）
        updateActive { it.copy(baseUrl = b, apiKey = k, model = m) }
    }

    fun getOpenAITemperature(): Double =
        activeProfile()?.temperature
            ?: (sp.getString(KEY_OPENAI_TEMPERATURE, DEFAULT_OPENAI_TEMPERATURE.toString())?.toDoubleOrNull() ?: DEFAULT_OPENAI_TEMPERATURE)

    fun saveOpenAITemperature(temp: Double) {
        sp.edit().putString(KEY_OPENAI_TEMPERATURE, temp.toString()).apply()
    }

    // ═══════════════════════════════════════════
    //  预设（运行模式）选择
    // ═══════════════════════════════════════════

    fun getPreset(): String? = sp.getString(KEY_PRESET, null)

    fun savePreset(id: String) {
        sp.edit().putString(KEY_PRESET, id).apply()
    }

    fun clearPreset() {
        sp.edit().remove(KEY_PRESET).apply()
    }

    fun getOpenAIMaxTokens(): Int =
        activeProfile()?.maxOutput ?: (sp.getString(KEY_OPENAI_MAX_TOKENS, DEFAULT_OPENAI_MAX_TOKENS.toString())?.toIntOrNull() ?: DEFAULT_OPENAI_MAX_TOKENS)

    fun saveOpenAIMaxTokens(tokens: Int) {
        sp.edit().putString(KEY_OPENAI_MAX_TOKENS, tokens.toString()).apply()
    }

    /**
     * 跳过 TLS 证书校验（信任任意服务端证书）。用于自签/内网 CA 的 OpenAI 兼容服务，
     * 此时服务端证书不在系统/内置 CA 信任链中，会触发 CERTIFICATE_UNKNOWN。
     * 默认关闭；仅在可信内网环境开启。
     */
    fun getOpenAIInsecureSkipVerify(): Boolean = activeProfile()?.insecureSkipVerify ?: sp.getBoolean(KEY_OPENAI_INSECURE_SKIP_VERIFY, false)

    /**
     * 当前档案是否走 Responses API。
     *
     * 档案级设置，**没有**全局兜底键：旧档案没有该字段时 [activeProfile] 解析出的就是 false，
     * 与「从没开启过」语义一致。这里也不做 SharedPreferences 兜底——档案切换才是唯一真相源。
     */
    fun getOpenAIUseResponsesApi(): Boolean = activeProfile()?.useResponsesApi ?: false

    /** 当前档案是否允许向 {baseUrl}/files 上传文档（Files API）。档案级开关，无全局兜底。 */
    fun getOpenAIFilesUploadEnabled(): Boolean = activeProfile()?.enableFilesUpload ?: false

    /**
     * 单次请求的读取超时（秒）；0 = 用客户端默认值（300 秒）。
     *
     * **全局 Agent 运行参数**，不是档案字段：它描述的是「这条链路有多慢」，
     * 与用哪个模型、哪个 Key 无关；放进档案会让同一份设置在多张卡片里各存一遍，
     * 用户改了一处、另一处还是旧值。存在 tab_bar_mode 里，与 retry_max 同轴。
     *
     * 缺省 [DEFAULT_LLM_READ_TIMEOUT_SEC]（10 秒）而不是 0：中转/聚合网关的首字节
     * 动辄要 8~10 秒，等满 300 秒才失败会让「其实早断了」的连接白占住整轮对话。
     */
    fun getLlmReadTimeoutSec(): Int =
        agentPrefs().getInt(PREF_LLM_READ_TIMEOUT_SEC, DEFAULT_LLM_READ_TIMEOUT_SEC)

    /** 写回「请求超时(秒)」；夹取到 0..600（0 = 客户端默认）。 */
    fun saveLlmReadTimeoutSec(sec: Int) {
        agentPrefs().edit().putInt(PREF_LLM_READ_TIMEOUT_SEC, sec.coerceIn(0, 600)).apply()
    }

    fun saveOpenAIInsecureSkipVerify(skip: Boolean) {
        sp.edit().putBoolean(KEY_OPENAI_INSECURE_SKIP_VERIFY, skip).apply()
    }

    /**
     * 思考强度（reasoning_effort）：开启深度思考时附加到请求体。
     *
     * 只设 4 个档位：low / medium / high / xhigh（见 [REASONING_EFFORT_LEVELS]）。
     * "none"（关闭思考）**不属于档位**——开不开思考由聊天页两个 HTML（chat.html /
     * chat_desktop.html）里的「深度思考」开关决定，OpenAIClient 按开关状态补发 none。
     *
     * 历史版本曾允许 "max"，但 SenseNova 等网关的枚举是 low/medium/high/xhigh/none，
     * 发 max 会直接报错：
     * `field ReasoningEffort invalid, should be one of: low, medium, high, xhigh, none`
     * 故读到时用 [normalizeReasoningEffort] 归一化（max→xhigh），避免旧配置继续触发 400。
     */
    fun getOpenAIReasoningEffort(): String {
        val v = activeProfile()?.reasoningEffort
            ?: (sp.getString(KEY_OPENAI_REASONING_EFFORT, DEFAULT_OPENAI_REASONING_EFFORT) ?: DEFAULT_OPENAI_REASONING_EFFORT)
        return normalizeReasoningEffort(v)
    }

    fun saveOpenAIReasoningEffort(effort: String) {
        updateActive { it.copy(reasoningEffort = normalizeReasoningEffort(effort)) }
    }

    /**
     * 归一化思考强度档位：只保留 4 个合法档，历史脏值降级到最近的合法档。
     *
     * **只做存储层归一化**，不是按端点的下发降级（那是 [com.mcp.llm.ReasoningEffort.plan]
     * 的职责）。真正的事实源在 ReasoningEffort，这里转调以免两处各维护一份档位表。
     */
    fun normalizeReasoningEffort(v: String): String =
        com.mcp.llm.ReasoningEffort.normalizeStored(v)

    // ──────────────────────────────────────────────────────
    //  OpenAI 多配置档案（文件夹样式）
    // ──────────────────────────────────────────────────────

    fun getOpenAIProfiles(): List<OpenAIProfileConfig> = profiles()

    // ──────────────────────────────────────────────────────
    //  AI 自动命名会话标题
    // ──────────────────────────────────────────────────────

    /**
     * 是否启用「会话首次收到回复后自动用 AI 起标题」。
     *
     * 默认开启：这是纯增益功能，且已被 titleSource 保护（用户手动命名的会话不会被覆盖）。
     * 关掉它的主要理由是省 token —— 每次新会话会额外发一次小请求。
     */
    fun isAutoTitleEnabled(): Boolean = sp.getBoolean(KEY_AUTO_TITLE_ENABLED, true)

    fun saveAutoTitleEnabled(v: Boolean) {
        sp.edit().putBoolean(KEY_AUTO_TITLE_ENABLED, v).apply()
    }

    fun getActiveOpenAIProfileId(): String? = sp.getString(KEY_OPENAI_ACTIVE_ID, null)

    fun setActiveOpenAIProfileId(id: String?) {
        sp.edit().putString(KEY_OPENAI_ACTIVE_ID, id).apply()
    }

    fun upsertOpenAIProfile(p: OpenAIProfileConfig) {
        val list = profiles().toMutableList()
        val idx = list.indexOfFirst { it.id == p.id }
        if (idx >= 0) list[idx] = p else list.add(p)
        saveProfiles(list)
        if (sp.getString(KEY_OPENAI_ACTIVE_ID, null) == null) {
            sp.edit().putString(KEY_OPENAI_ACTIVE_ID, p.id).apply()
        }
    }

    fun deleteOpenAIProfile(id: String) {
        val list = profiles().filter { it.id != id }.toMutableList()
        saveProfiles(list)
        if (sp.getString(KEY_OPENAI_ACTIVE_ID, null) == id) {
            sp.edit().putString(KEY_OPENAI_ACTIVE_ID, list.firstOrNull()?.id).apply()
        }
    }

    fun createOpenAIProfile(model: String): OpenAIProfileConfig {
        val p = OpenAIProfileConfig(
            id = java.util.UUID.randomUUID().toString(),
            model = model.ifBlank { DEFAULT_OPENAI_MODEL },
            baseUrl = DEFAULT_OPENAI_BASE_URL,
            apiKey = "",
            temperature = DEFAULT_OPENAI_TEMPERATURE,
            maxOutput = DEFAULT_OPENAI_MAX_TOKENS,
            contextWindow = DEFAULT_OPENAI_CONTEXT_WINDOW,
            maxInput = DEFAULT_OPENAI_MAX_INPUT,
            insecureSkipVerify = false,
            reasoningEffort = DEFAULT_OPENAI_REASONING_EFFORT
        )
        upsertOpenAIProfile(p)
        return p
    }

    fun resetOpenAIProfiles(): OpenAIProfileConfig {
        val p = OpenAIProfileConfig(
            id = java.util.UUID.randomUUID().toString(),
            model = DEFAULT_OPENAI_MODEL,
            baseUrl = DEFAULT_OPENAI_BASE_URL,
            apiKey = "",
            temperature = DEFAULT_OPENAI_TEMPERATURE,
            maxOutput = DEFAULT_OPENAI_MAX_TOKENS,
            contextWindow = DEFAULT_OPENAI_CONTEXT_WINDOW,
            maxInput = DEFAULT_OPENAI_MAX_INPUT,
            insecureSkipVerify = false,
            reasoningEffort = DEFAULT_OPENAI_REASONING_EFFORT
        )
        saveProfiles(listOf(p))
        sp.edit().putString(KEY_OPENAI_ACTIVE_ID, p.id).apply()
        return p
    }

    // ──────────────────────────────────────────────────────
    //  OpenAI 档案 · API 分组 与 模型列表导入
    // ──────────────────────────────────────────────────────

    /**
     * 档案的所属分组名：优先用已保存的 groupName，为空时按 baseUrl 推导。
     *
     * 旧档案无此字段（parseProfiles 给空串），此处兜底推导，保证升级后立刻有分组可看。
     * 推导规则与 groupKeyOf 同源，避免「归并按 baseUrl、显示按名字」两边分叉。
     */
    fun groupNameOf(p: OpenAIProfileConfig): String {
        if (p.groupName.isNotBlank()) return p.groupName
        return deriveGroupName(p.baseUrl)
    }

    /**
     * 分组的归并键：按 baseUrl 归并（需求：以 api 分组）。
     *
     * 用规范化 baseUrl 而不是 groupName 做键 —— 名字可改、可重名，
     * 而 baseUrl 才是「同一个 API」的客观判据。空 baseUrl 归到同一组「未设置」。
     */
    fun groupKeyOf(p: OpenAIProfileConfig): String = normalizeBaseUrlKey(p.baseUrl)

    /** 按 API 分组聚合档案：组内顺序 = 档案顺序，组顺序 = 首次出现顺序。 */
    fun getOpenAIProfileGroups(): List<OpenAIProfileGroup> {
        val out = LinkedHashMap<String, MutableList<OpenAIProfileConfig>>()
        for (pr in profiles()) {
            out.getOrPut(groupKeyOf(pr)) { mutableListOf() }.add(pr)
        }
        return out.map { (key, list) ->
            OpenAIProfileGroup(
                key = key,
                name = list.firstOrNull()?.let { groupNameOf(it) } ?: DEFAULT_OPENAI_GROUP_NAME,
                baseUrl = list.firstOrNull()?.baseUrl ?: "",
                profiles = list,
            )
        }
    }

    /** 重命名一个分组：把该分组下所有档案的 groupName 统一改写。 */
    fun renameOpenAIProfileGroup(groupKey: String, newName: String) {
        val name = newName.trim()
        if (name.isEmpty()) return
        val list = profiles().toMutableList()
        var changed = false
        for (i in list.indices) {
            if (groupKeyOf(list[i]) == groupKey && list[i].groupName != name) {
                list[i] = list[i].copy(groupName = name)
                changed = true
            }
        }
        if (changed) saveProfiles(list)
    }

    /**
     * 新建档案并指定全部关键参数（供「拉取模型列表 → 多选」批量导入使用）。
     *
     * 与 createOpenAIProfile 的区别：那个是设置页手填模型名的入口，走默认 baseUrl；
     * 这个的 baseUrl / key / 温度等由调用方从当前编辑中的档案带过来。
     *
     * 同分组下同名模型不重复创建：命中已有档案时直接返回它（幂等），
     * 避免用户重复点导入生成一堆一模一样的卡片。
     */
    fun createOpenAIProfileFrom(
        model: String,
        baseUrl: String,
        apiKey: String,
        temperature: Double,
        maxOutput: Int,
        contextWindow: Int,
        maxInput: Int,
        insecureSkipVerify: Boolean,
        reasoningEffort: String,
        groupName: String = "",
    ): OpenAIProfileConfig {
        val name = model.trim().ifBlank { DEFAULT_OPENAI_MODEL }
        val key = normalizeBaseUrlKey(baseUrl)
        val existing = profiles().firstOrNull { it.model == name && groupKeyOf(it) == key }
        if (existing != null) return existing
        val pr = OpenAIProfileConfig(
            id = java.util.UUID.randomUUID().toString(),
            model = name,
            baseUrl = baseUrl,
            apiKey = apiKey,
            temperature = temperature,
            maxOutput = maxOutput,
            contextWindow = contextWindow,
            maxInput = maxInput,
            insecureSkipVerify = insecureSkipVerify,
            reasoningEffort = normalizeReasoningEffort(reasoningEffort),
            groupName = groupName.trim(),
        )
        upsertOpenAIProfile(pr)
        return pr
    }

    /**
     * 从 baseUrl 推导分组显示名 = **供应商名称**。
     *
     * 为什么不能只显示域名：模型下拉与设置页都按「供应商/模型」展示，
     * 域名（token.sensenova.cn / dashscope.aliyuncs.com）对用户不是「供应商名」，
     * 而且同一供应商常有多个域名（官方 / 兼容模式 / 内网代理）。
     *
     * 已知供应商给友好名；认不出的回退主机名 —— 那仍比空串有用，
     * 且用户随时可以在分组头重命名覆盖（groupName 优先于本函数）。
     */
    private fun deriveGroupName(baseUrl: String): String {
        val host = hostOf(baseUrl)
        if (host.isBlank()) return DEFAULT_OPENAI_GROUP_NAME
        return providerNameOf(host)
    }

    /** 主机名 → 供应商友好名；未识别返回主机名本身。 */
    internal fun providerNameOf(host: String): String = providerNameOfHost(host)

    /** 归并键：小写、去 scheme/端口/路径/尾斜杠；空 baseUrl 返回空串。 */
    private fun normalizeBaseUrlKey(baseUrl: String): String {
        val raw = baseUrl.trim()
        if (raw.isEmpty()) return ""
        var s = raw.lowercase()
        s = s.removePrefix("https://").removePrefix("http://")
        s = s.substringBefore('?').substringBefore('#').trimEnd('/')
        return s
    }

    /** 取主机名（不含端口）：用于分组显示名。 */
    private fun hostOf(baseUrl: String): String {
        var s = baseUrl.trim().lowercase()
        if (s.isEmpty()) return ""
        s = s.removePrefix("https://").removePrefix("http://")
        s = s.substringBefore('/').substringBefore('?')
        // IPv6 形如 [::1]:8080，方括号内可能含冒号，先取出再返回
        if (s.startsWith("[")) {
            val end = s.indexOf(']')
            if (end > 0) return s.substring(1, end)
        }
        return s.substringBefore(':')
    }

    // ═══════════════════════════════════════════
    //  Web 自动化后端配置
    // ═══════════════════════════════════════════

    /**
     * 取当前生效的 Web 自动化配置（= 激活档案）。
     *
     * 多档案改造后这个「单份」入口仍然保留，且是全 App 的唯一读取点：
     * WebAutomationClient / Driver 只关心「现在用哪套选择器」，不该知道档案有几个。
     * 档案的增删改与切换属于设置页的事，只动 getWebAutomationProfiles 系列。
     */
    fun getWebAutomationConfig(): com.mcp.llm.WebAutomationConfig =
        activeWebAutomationProfile() ?: com.mcp.llm.WebAutomationSites.DEFAULT

    /**
     * 保存整份 Web 自动化配置（写回**当前激活档案**）。
     *
     * 兼容语义：改造前这是「保存那份唯一配置」。现在若还没有任何档案，
     * 会以传入配置为准建一份并激活——旧调用方（ConfigBackup 恢复、兼容 setter）
     * 因此无需改动即可继续工作。
     */
    fun setWebAutomationConfig(config: com.mcp.llm.WebAutomationConfig) {
        val list = waProfiles().toMutableList()
        val id = sp.getString(KEY_WA_ACTIVE_ID, null)
        val idx = list.indexOfFirst { it.id == id }
        if (idx >= 0) list[idx] = config else list.add(config)
        saveWaProfiles(list)
        if (id == null) sp.edit().putString(KEY_WA_ACTIVE_ID, config.id).apply()
    }

    // ── Web 自动化：多档案（与 OpenAI 档案同构）─────────────────────────

    /** 全部 Web 自动化档案。首次调用会把旧的单份配置迁移成一份档案。 */
    fun getWebAutomationProfiles(): List<com.mcp.llm.WebAutomationConfig> = waProfiles()

    fun getActiveWebAutomationProfileId(): String? = sp.getString(KEY_WA_ACTIVE_ID, null)

    /**
     * 切换激活档案。传 null 等于「用列表第一份」。
     *
     * 同步落盘：切档是用户明确的一次选择，异步写在被杀进程时会退回旧档，
     * 用户下次打开发现「切的档没生效」。
     */
    fun setActiveWebAutomationProfileId(id: String?) {
        sp.edit().putString(KEY_WA_ACTIVE_ID, id).commit()
    }

    /** 新增或更新一份档案（按 id 匹配）。 */
    fun upsertWebAutomationProfile(config: com.mcp.llm.WebAutomationConfig) {
        val list = waProfiles().toMutableList()
        val idx = list.indexOfFirst { it.id == config.id }
        if (idx >= 0) list[idx] = config else list.add(config)
        // 同步落盘：这是**用户主动操作**（新建/保存配置）的结果，
        // 用 apply() 时用户点完保存立刻杀进程就会丢——「新建完再启动又没了」。
        saveWaProfilesSync(list)
        if (sp.getString(KEY_WA_ACTIVE_ID, null) == null) {
            sp.edit().putString(KEY_WA_ACTIVE_ID, config.id).commit()
        }
    }

    /** 删除一份档案；删的是激活档案时自动切到列表第一份。 */
    fun deleteWebAutomationProfile(id: String) {
        val list = waProfiles().filter { it.id != id }.toMutableList()
        saveWaProfiles(list)
        // 同步修正激活 id：异步 apply 的间隙里如果进程被杀，会留下指向已删档案的悬空 id。
        // 悬空本身有兜底（activeWebAutomationProfile 会回退到列表第一份），但同步写更省心。
        if (sp.getString(KEY_WA_ACTIVE_ID, null) == id) {
            sp.edit().putString(KEY_WA_ACTIVE_ID, list.firstOrNull()?.id).commit()
        }
    }

    /**
     * 新建一份档案。
     *
     * 默认值沿用当前激活档案的**选择器**（站点大概率还是同一个，用户只需改地址/名字），
     * 但 id 与 name 必须独立，否则列表里两行看起来一模一样、无法区分。
     */
    fun createWebAutomationProfile(name: String): com.mcp.llm.WebAutomationConfig {
        val base = activeWebAutomationProfile() ?: com.mcp.llm.WebAutomationSites.DEFAULT
        val p = base.copy(
            id = java.util.UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "新站点" },
        )
        upsertWebAutomationProfile(p)
        return p
    }

    /** 激活档案；列表为空时返回 null（调用方各自兜底到 DEFAULT）。 */
    private fun activeWebAutomationProfile(): com.mcp.llm.WebAutomationConfig? {
        val list = waProfiles()
        val id = sp.getString(KEY_WA_ACTIVE_ID, null)
        return list.firstOrNull { it.id == id } ?: list.firstOrNull()
    }

    /**
     * 读档案列表，并在**首次**访问时完成 v1 → v2 迁移。
     *
     * 迁移策略：把旧的单份 JSON 原样变成列表里的第一份（id/name 保持）。
     * 用 KEY_WA_PROFILES_JSON 是否存在做一次性判据——迁移完就写入了，
     * 后续不会再走这条分支，也不会覆盖用户新建的档案。
     */
    private fun waProfiles(): List<com.mcp.llm.WebAutomationConfig> {
        // 判据是「解析结果为空」而不是 `sp.contains(KEY_WA_PROFILES_JSON)`。
        //
        // 为什么不能用 contains：apply() 是**异步落盘**，进程在写盘前被杀就丢数据；
        // 更糟的是旧版迁移路径每次都先 save 再返回，一旦这次写盘失败，下次冷启动
        // 又走一遍迁移分支 —— 用户看到的就是「新建完，杀掉再启动又没了」的循环。
        // 以「能不能解析出非空列表」为准，任何一次成功落盘都会让迁移永久停止。
        val raw = sp.getString(KEY_WA_PROFILES_JSON, null)
        val parsed = if (raw == null) emptyList()
        else runCatching { parseWaProfiles(raw) }.getOrDefault(emptyList())
        if (raw != null) return parsed

        // 走到这里说明**从未写过**档案列表（raw == null）。
        //
        // 判据必须是「键不存在」，不能是「解析结果为空」——空列表是合法状态：
        // 用户可以把配置全删光。若以空列表为迁移触发条件，删光之后下一次读取
        // 又会凭空冒出 DEFAULT 档案，用户永远删不干净，且每次冷启动都「有配置了」。
        //
        // 迁移用 commit()：只在首次发生，必须落盘后再返回，否则同一进程内紧接着的
        // 读取仍看到 null，会再迁移一次并把用户刚建的档案覆盖掉。
        val legacy = sp.getString(KEY_WA_CONFIG_JSON, null)
        val first = if (legacy == null) com.mcp.llm.WebAutomationSites.DEFAULT
        else parseWaConfig(legacy) ?: com.mcp.llm.WebAutomationSites.DEFAULT
        saveWaProfilesSync(listOf(first))
        if (sp.getString(KEY_WA_ACTIVE_ID, null) == null) {
            sp.edit().putString(KEY_WA_ACTIVE_ID, first.id).commit()
        }
        return listOf(first)
    }

    private fun saveWaProfiles(list: List<com.mcp.llm.WebAutomationConfig>) {
        val arr = JSONArray()
        for (p in list) arr.put(waConfigToJson(p))
        sp.edit().putString(KEY_WA_PROFILES_JSON, arr.toString()).apply()
    }

    /**
     * 同步落盘的版本，只用于一次性迁移。
     *
     * commit() 会阻塞到写盘完成（毫秒级），代价可接受；换来的是「迁移后立刻读到」的确定性。
     * 用 apply() 时若紧接着再调 waProfiles()（同一次冷启动内会发生多次），
     * 读到的仍是空列表 → 再迁移一次 → 列表被反复重置。
     */
    private fun saveWaProfilesSync(list: List<com.mcp.llm.WebAutomationConfig>) {
        val arr = JSONArray()
        for (p in list) arr.put(waConfigToJson(p))
        sp.edit().putString(KEY_WA_PROFILES_JSON, arr.toString()).commit()
    }

    private fun parseWaProfiles(raw: String): List<com.mcp.llm.WebAutomationConfig> {
        val arr = JSONArray(raw)
        val out = ArrayList<com.mcp.llm.WebAutomationConfig>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(waConfigFromJson(o))
        }
        return out
    }

    private fun parseWaConfig(raw: String): com.mcp.llm.WebAutomationConfig? =
        runCatching { waConfigFromJson(JSONObject(raw)) }.getOrNull()

    /**
     * 把一份 Web 自动化配置序列化为 JSON。
     *
     * public 而非 internal：ConfigBackup 在 **:app 模块**，与 :llm 是编译单元级的两个模块，
     * Kotlin 的 internal 只在同一模块内可见——internal 会让 app 侧备份/恢复编译不过。
     * 同理见 [waConfigFromJson]。
     */
    fun waConfigToJson(p: com.mcp.llm.WebAutomationConfig): JSONObject = JSONObject()
        .put("id", p.id)
        .put("name", p.name)
        .put("siteUrl", p.siteUrl)
        .put("newChatSelector", p.newChatSelector)
        .put("inputSelector", p.inputSelector)
        .put("sendSelector", p.sendSelector)
        .put("contentSelector", p.contentSelector)
        .put("thinkingSelector", p.thinkingSelector)
        .put("stopSelector", p.stopSelector)
        .put("sessionListSelector", p.sessionListSelector)
        .put("useEnterToSend", p.useEnterToSend)
        .put("desktopMode", p.desktopMode)

    /**
     * 从 JSON 还原一份配置。
     *
     * contentSelector 兼容旧键 replySelector：v1 时期曾用过后者，
     * 直接丢弃会让老用户的正文选择器凭空消失（表现为「升级后读不到回复」）。
     */
    /** 从 JSON 还原一份配置（与 [waConfigToJson] 互逆，同样因跨模块而 public）。 */
    fun waConfigFromJson(o: JSONObject): com.mcp.llm.WebAutomationConfig {
        val d = com.mcp.llm.WebAutomationSites.DEFAULT
        return com.mcp.llm.WebAutomationConfig(
            id = o.optString("id", d.id),
            name = o.optString("name", d.name),
            siteUrl = o.optString("siteUrl", d.siteUrl),
            newChatSelector = o.optString("newChatSelector", ""),
            inputSelector = o.optString("inputSelector", ""),
            sendSelector = o.optString("sendSelector", ""),
            contentSelector = o.optString("contentSelector", o.optString("replySelector", "")),
            thinkingSelector = o.optString("thinkingSelector", ""),
            stopSelector = o.optString("stopSelector", ""),
            sessionListSelector = o.optString("sessionListSelector", ""),
            useEnterToSend = o.optBoolean("useEnterToSend", false),
            desktopMode = o.optBoolean("desktopMode", false),
        )
    }

    /** 兼容旧接口：读站点地址。 */
    fun getWebAutomationSiteUrl(): String = getWebAutomationConfig().siteUrl

    /** 兼容旧接口：改站点地址（其余字段保留）。 */
    fun setWebAutomationSiteUrl(url: String) {
        setWebAutomationConfig(getWebAutomationConfig().copy(siteUrl = url.trim()))
    }

    fun getOpenAIContextWindow(): Int = activeProfile()?.contextWindow ?: 0

    fun getOpenAIMaxInput(): Int = activeProfile()?.maxInput ?: 0

    // ═══════════════════════════════════════════
    //  DeepSeek 逆向协议：上下文窗口配置
    // ═══════════════════════════════════════════
    // DeepSeek 服务端维护会话上下文，本地无法直接裁剪；但用户可设置上下文窗口
    // 大小，使 Token 看板可视化用量、并在接近阈值时触发「摘要→新建服务端会话」的
    // 自动压缩（session rotation），避免会话满后卡死。

    /** DeepSeek 逆向协议的上下文窗口（tokens）；0 = 未配置（不监控、不自动压缩）。 */
    fun getDeepSeekContextWindow(): Int = sp.getString(KEY_DEEPSEEK_CONTEXT_WINDOW, "0")?.toIntOrNull() ?: 0

    fun saveDeepSeekContextWindow(v: Int) { sp.edit().putString(KEY_DEEPSEEK_CONTEXT_WINDOW, v.toString()).apply() }

    /** DeepSeek 逆向协议的最大输入（tokens）；0 = 不限制。 */
    fun getDeepSeekMaxInput(): Int = sp.getString(KEY_DEEPSEEK_MAX_INPUT, "0")?.toIntOrNull() ?: 0

    fun saveDeepSeekMaxInput(v: Int) { sp.edit().putString(KEY_DEEPSEEK_MAX_INPUT, v.toString()).apply() }

    private fun activeProfile(): OpenAIProfileConfig? {
        val list = profiles()
        val id = sp.getString(KEY_OPENAI_ACTIVE_ID, null)
        return list.firstOrNull { it.id == id } ?: list.firstOrNull()
    }

    private fun profiles(): List<OpenAIProfileConfig> {
        if (!sp.contains(KEY_OPENAI_PROFILES_JSON)) buildFirstProfileFromLegacy()
        val raw = sp.getString(KEY_OPENAI_PROFILES_JSON, null) ?: return emptyList()
        return try { parseProfiles(raw) } catch (_: Exception) { emptyList() }
    }

    private fun saveProfiles(list: List<OpenAIProfileConfig>) {
        val arr = JSONArray()
        for (pr in list) {
            arr.put(JSONObject().apply {
                put("id", pr.id)
                put("model", pr.model)
                put("baseUrl", pr.baseUrl)
                put("apiKey", pr.apiKey)
                put("temperature", pr.temperature)
                put("maxOutput", pr.maxOutput)
                put("contextWindow", pr.contextWindow)
                put("maxInput", pr.maxInput)
                put("insecureSkipVerify", pr.insecureSkipVerify)
                put("reasoningEffort", pr.reasoningEffort)
                put("groupName", pr.groupName)
                put("useResponsesApi", pr.useResponsesApi)
                // ⚠️ 新增字段必须**三个地方一起改**：saveProfiles / parseProfiles / 备份导入导出。
                // enableFilesUpload 就是漏了这两处：界面上开关点了、内存对象也改了，
                // 但 saveProfiles 不写它 → 落盘后 parseProfiles 读回默认 false，表现为「打开又自己关掉」。
                put("enableFilesUpload", pr.enableFilesUpload)
            })
        }
        sp.edit().putString(KEY_OPENAI_PROFILES_JSON, arr.toString()).apply()
    }

    private fun parseProfiles(raw: String): List<OpenAIProfileConfig> {
        val arr = JSONArray(raw)
        val out = mutableListOf<OpenAIProfileConfig>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                OpenAIProfileConfig(
                    id = o.optString("id", java.util.UUID.randomUUID().toString()),
                    model = o.optString("model", DEFAULT_OPENAI_MODEL),
                    baseUrl = o.optString("baseUrl", DEFAULT_OPENAI_BASE_URL),
                    apiKey = o.optString("apiKey", ""),
                    temperature = o.optDouble("temperature", DEFAULT_OPENAI_TEMPERATURE),
                    maxOutput = o.optInt("maxOutput", DEFAULT_OPENAI_MAX_TOKENS),
                    contextWindow = o.optInt("contextWindow", 0),
                    maxInput = o.optInt("maxInput", 0),
                    insecureSkipVerify = o.optBoolean("insecureSkipVerify", false),
                    reasoningEffort = o.optString("reasoningEffort", DEFAULT_OPENAI_REASONING_EFFORT),
                    // 旧档案没有该字段：optString 给空串，由 groupNameOf() 按 baseUrl 兜底推导。
                    groupName = o.optString("groupName", ""),
                    // 旧档案没有该字段 → 默认 false（继续走 Chat Completions），升级不改变既有行为。
                    useResponsesApi = o.optBoolean("useResponsesApi", false),
                    // 同上：旧档案没有该字段 → 默认 false（不上传文档）。
                    enableFilesUpload = o.optBoolean("enableFilesUpload", false)
                )
            )
        }
        return out
    }

    private fun buildFirstProfileFromLegacy() {
        val tab = appContext.getSharedPreferences("tab_bar_mode", android.content.Context.MODE_PRIVATE)
        val p = OpenAIProfileConfig(
            id = java.util.UUID.randomUUID().toString(),
            model = sp.getString(KEY_OPENAI_MODEL, DEFAULT_OPENAI_MODEL) ?: DEFAULT_OPENAI_MODEL,
            baseUrl = sp.getString(KEY_OPENAI_BASE_URL, DEFAULT_OPENAI_BASE_URL) ?: DEFAULT_OPENAI_BASE_URL,
            apiKey = sp.getString(KEY_OPENAI_API_KEY, "") ?: "",
            temperature = sp.getString(KEY_OPENAI_TEMPERATURE, DEFAULT_OPENAI_TEMPERATURE.toString())?.toDoubleOrNull() ?: DEFAULT_OPENAI_TEMPERATURE,
            maxOutput = sp.getString(KEY_OPENAI_MAX_TOKENS, DEFAULT_OPENAI_MAX_TOKENS.toString())?.toIntOrNull() ?: DEFAULT_OPENAI_MAX_TOKENS,
            contextWindow = tab.getInt("context_window_tokens", 0),
            maxInput = tab.getInt("max_input_tokens", 0),
            insecureSkipVerify = sp.getBoolean(KEY_OPENAI_INSECURE_SKIP_VERIFY, false),
            reasoningEffort = sp.getString(KEY_OPENAI_REASONING_EFFORT, DEFAULT_OPENAI_REASONING_EFFORT) ?: DEFAULT_OPENAI_REASONING_EFFORT
        )
        saveProfiles(listOf(p))
        sp.edit().putString(KEY_OPENAI_ACTIVE_ID, p.id).apply()
    }

    private fun updateActive(mut: (OpenAIProfileConfig) -> OpenAIProfileConfig) {
        val list = profiles().toMutableList()
        val id = sp.getString(KEY_OPENAI_ACTIVE_ID, null) ?: return
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return
        list[idx] = mut(list[idx])
        saveProfiles(list)
    }

    // ═══════════════════════════════════════════
    //  语音配置（转写 / TTS，仅 OpenAI 兼容后端）
    //  每个方向一套：开关、端点 URL（留空则从 Base URL 推导）、
    //  独立 API Key（留空则回退 OpenAI API Key）、模型（留空则用默认）。
    // ═══════════════════════════════════════════

    fun isAudioTranscribeEnabled(): Boolean = sp.getBoolean(KEY_AUDIO_TRANSCRIBE_ENABLED, true)
    fun saveAudioTranscribeEnabled(v: Boolean) { sp.edit().putBoolean(KEY_AUDIO_TRANSCRIBE_ENABLED, v).apply() }

    fun getAudioTranscribeUrl(): String = sp.getString(KEY_AUDIO_TRANSCRIBE_URL, "") ?: ""
    fun saveAudioTranscribeUrl(v: String) { sp.edit().putString(KEY_AUDIO_TRANSCRIBE_URL, v).apply() }

    fun getAudioTranscribeApiKey(): String = sp.getString(KEY_AUDIO_TRANSCRIBE_API_KEY, "") ?: ""
    fun saveAudioTranscribeApiKey(v: String) { sp.edit().putString(KEY_AUDIO_TRANSCRIBE_API_KEY, v).apply() }

    fun getAudioTranscribeModel(): String = sp.getString(KEY_AUDIO_TRANSCRIBE_MODEL, "") ?: ""
    fun saveAudioTranscribeModel(v: String) { sp.edit().putString(KEY_AUDIO_TRANSCRIBE_MODEL, v).apply() }

    fun isAudioTtsEnabled(): Boolean = sp.getBoolean(KEY_AUDIO_TTS_ENABLED, true)
    fun saveAudioTtsEnabled(v: Boolean) { sp.edit().putBoolean(KEY_AUDIO_TTS_ENABLED, v).apply() }

    /**
     * 语音合成 API Key：DeepSeek 原生 TTS 专用（sk-...）。
     *
     * 与联网工具**同一个键、同一套解析口径**（见 resolveDeepSeekWebApiKey）：
     *   手填 Key → API 档案（baseUrl 命中 api.deepseek.com）→ 都没有才算缺 Key。
     * 两个面板因此长得一样，在语音里填的 Key，联网那边也认（反之亦然）。
     *
     * 历史键 `audio_tts_api_key` 已弃用：旧值在启动迁移里一次性并进新键，
     * 之后只认这一个键，避免「两份 Key 各存一半、以谁为准」的分叉。
     */
    fun getAudioTtsApiKey(): String = sp.getString(KEY_DS_API_KEY, "") ?: ""
    fun saveAudioTtsApiKey(v: String) { sp.edit().putString(KEY_DS_API_KEY, v).apply() }

    /** 气泡朗读是否改用 Android 系统 TTS（离线，不调 DeepSeek TTS），默认关闭。 */
    fun isAudioUseSystemTts(): Boolean = sp.getBoolean(KEY_AUDIO_USE_SYSTEM_TTS, false)
    fun saveAudioUseSystemTts(v: Boolean) { sp.edit().putBoolean(KEY_AUDIO_USE_SYSTEM_TTS, v).apply() }

    // ── DeepSeek 语音合成（/v1/tools/tts）──────────────────────────────

    /** DeepSeek TTS 音色：stella（女声，默认） / tide（男声）。 */
    fun getAudioTtsDeepseekVoice(): String =
        sp.getString(KEY_AUDIO_TTS_DEEPSEEK_VOICE, DEFAULT_DEEPSEEK_TTS_VOICE) ?: DEFAULT_DEEPSEEK_TTS_VOICE
    fun saveAudioTtsDeepseekVoice(v: String) { sp.edit().putString(KEY_AUDIO_TTS_DEEPSEEK_VOICE, v).apply() }

    // ── 语音合成：单一入口（端点 URL）+ 按 URL 判协议 ──────────────────
    //
    // 设置页只留一个「语音合成端点」输入框，协议由它的 host 决定：
    //   api.deepseek.com    → DeepSeek 原生 /v1/tools/tts（私有扁平请求体）
    //   api.xiaomimimo.com  → MiMo chat 方言（messages + 顶层 audio，无 /audio/speech）
    //   其它任何 host        → 标准 OpenAI /v1/audio/speech（通用路径）
    // 接新厂商只需填 URL：host 不认识就自动落进通用分支，不必再加开关。

    /** 语音合成端点；空 = DeepSeek 原生默认（与改造前行为一致）。 */
    fun getAudioTtsEndpoint(): String = sp.getString(KEY_AUDIO_TTS_ENDPOINT, "") ?: ""
    fun saveAudioTtsEndpoint(v: String) { sp.edit().putString(KEY_AUDIO_TTS_ENDPOINT, v.trim()).apply() }

    /** 语音合成专用 Key；空则按端点 host 扫 API 档案，再退到 DeepSeek 联网那把。 */
    fun getAudioTtsKey(): String = sp.getString(KEY_AUDIO_TTS_KEY, "") ?: ""
    fun saveAudioTtsKey(v: String) { sp.edit().putString(KEY_AUDIO_TTS_KEY, v.trim()).apply() }

    /** 音色：通用自由文本（各协议默认值见 defaultTtsVoiceFor），空 = 用协议默认。 */
    fun getAudioTtsVoice(): String {
        val v = sp.getString(KEY_AUDIO_TTS_VOICE, "") ?: ""
        if (v.isNotBlank()) return v
        // 旧键兜底：升级后用户原先选的 stella/tide 不该静默失效。
        return sp.getString(KEY_AUDIO_TTS_DEEPSEEK_VOICE, "") ?: ""
    }
    fun saveAudioTtsVoice(v: String) { sp.edit().putString(KEY_AUDIO_TTS_VOICE, v.trim()).apply() }

    /**
     * 按协议取**合法**音色：用户填的值不属于该协议时回退到该协议的默认值。
     *
     * 为什么必须有这一层：音色是一个自由文本键，而契约是「换端点不换音色」。
     * 用户在 DeepSeek 下选了 tide，接着把端点改成 MiMo —— 音色照旧发过去，
     * 服务端只回一个 400（invalid voice），界面上看不出是哪个字段错了。
     * 设置页允许自由输入（各厂商音色表差别太大，枚举会把人卡死），
     * 校验就只能落在发请求这一刻。
     *
     * @return 实际会发给服务端的音色名
     */
    fun audioTtsVoiceFor(protocol: String): String {
        val raw = getAudioTtsVoice().trim()
        if (raw.isEmpty()) return defaultTtsVoiceFor(protocol)
        val allowed = ttsVoiceWhitelist(protocol)
        // 空集合表示该协议不限制音色（通用 OpenAI 分支各家自定义太多，不做白名单）。
        if (allowed.isEmpty()) return raw
        // 大小写不敏感：MiMo 的 Mia / Milo 这类名字用户很容易全小写敲进来。
        return allowed.firstOrNull { it.equals(raw, ignoreCase = true) } ?: defaultTtsVoiceFor(protocol)
    }

    /** 该音色是否会被 [audioTtsVoiceFor] 原样采用（设置页做实时提示用）。 */
    fun isAudioTtsVoiceValid(protocol: String, voice: String): Boolean {
        val v = voice.trim()
        if (v.isEmpty()) return true
        val allowed = ttsVoiceWhitelist(protocol)
        if (allowed.isEmpty()) return true
        return allowed.any { it.equals(v, ignoreCase = true) }
    }

    /** 模型名：MiMo 必填（默认 mimo-v2.5-tts），其它协议可留空。 */
    fun getAudioTtsModel(): String = sp.getString(KEY_AUDIO_TTS_MODEL, "") ?: ""
    fun saveAudioTtsModel(v: String) { sp.edit().putString(KEY_AUDIO_TTS_MODEL, v.trim()).apply() }

    /** 风格指令：仅 MiMo 等 chat 方言用作 user 消息，其它协议忽略。 */
    fun getAudioTtsStyle(): String = sp.getString(KEY_AUDIO_TTS_STYLE, "") ?: ""
    fun saveAudioTtsStyle(v: String) { sp.edit().putString(KEY_AUDIO_TTS_STYLE, v.trim()).apply() }

    /**
     * 解析语音合成 Key：手填 → 扫 API 档案（baseUrl host 与端点 host 一致的那份）
     * → DeepSeek 原生端点额外复用「联网工具」那把（历史口径不变）。
     *
     * 扫档案按 host 匹配而非固定域名：用户为 MiMo/其它网关建的档案，
     * 填完端点就能直接复用，不必再抄一遍 Key。
     */
    fun resolveAudioTtsApiKey(): String? {
        val manual = getAudioTtsKey().trim()
        if (manual.isNotEmpty()) return manual
        val host = extractHost(getAudioTtsEndpoint())
        if (host != null) {
            val ordered = listOfNotNull(activeProfile()) + profiles()
            val hit = ordered.firstOrNull { extractHost(it.baseUrl) == host && it.apiKey.isNotBlank() }
            if (hit != null) {
                val k = (hit.apiKey ?: "").trim()
                if (k.isNotEmpty()) return k
            }
        }
        if (audioTtsProtocolOf(getAudioTtsEndpoint()) == TTS_PROTOCOL_DEEPSEEK) {
            return resolveDeepSeekWebApiKey()
        }
        return null
    }

    /** 语音合成缺 Key 时的可读提示（按端点给出该去哪儿填）。 */
    fun audioTtsKeyMissingHint(): String {
        val host = extractHost(getAudioTtsEndpoint())
        val at = if (host.isNullOrBlank()) DEEPSEEK_API_HOST else host
        return "语音合成缺少 API Key：在「设置 → 语音」的合成 Key 填入 sk-...，或到「模型配置」新建一份 baseUrl 指向 $at 的档案并填 Key。"
    }

    /** 朗读前是否去除 Markdown 标记（DeepSeek TTS 的 filter_markdown，默认开）。 */
    fun isAudioTtsFilterMarkdown(): Boolean = sp.getBoolean(KEY_AUDIO_TTS_FILTER_MARKDOWN, true)
    fun saveAudioTtsFilterMarkdown(v: Boolean) { sp.edit().putBoolean(KEY_AUDIO_TTS_FILTER_MARKDOWN, v).apply() }

    // DeepSeek web tools branch (/v1/tools/search + /v1/tools/fetch).
    // Semantics: a backend branch of the SAME tools (web_search / web_fetch), not new tools.
    // Key is the OpenAI-compatible API key (sk-...), unrelated to DEEPSEEK_REVERSE login state.

    fun isDeepSeekWebToolsEnabled(): Boolean = sp.getBoolean(KEY_DS_WEB_TOOLS_ENABLED, false)
    fun saveDeepSeekWebToolsEnabled(v: Boolean) { sp.edit().putBoolean(KEY_DS_WEB_TOOLS_ENABLED, v).apply() }

    // 已下线：曾经问「要不要复用 API 档案里的 Key」。联网与语音既然共用同一把 Key，
    // 「手填优先、没有就扫档案」就是唯一合理的口径；再留一个开关只会多出一种白忙的组合。
    // 读写函数保留只为兼容旧备份（导入时该键会被忽略），新界面不再出现这个开关。
    fun isDeepSeekWebUseProfile(): Boolean = sp.getBoolean(KEY_DS_WEB_USE_PROFILE, true)
    fun saveDeepSeekWebUseProfile(v: Boolean) { sp.edit().putBoolean(KEY_DS_WEB_USE_PROFILE, v).apply() }

    /**
     * DeepSeek OpenAI 兼容 Key 的**唯一**手填入口。联网工具与语音合成共用（语音的
     * getAudioTtsApiKey / saveAudioTtsApiKey 就是它的别名）：两者打的是同一个域名
     * （api.deepseek.com 的工具接口），没有任何理由存两份 Key。
     */
    fun getDeepSeekWebApiKey(): String = sp.getString(KEY_DS_API_KEY, "") ?: ""
    fun saveDeepSeekWebApiKey(v: String) { sp.edit().putString(KEY_DS_API_KEY, v).apply() }

    fun findDeepSeekProfileForWebTools(): OpenAIProfileConfig? {
        val ordered = listOfNotNull(activeProfile()) + profiles()
        return ordered.firstOrNull { isDeepSeekBaseUrl(it.baseUrl) && it.apiKey.isNotBlank() }
    }

    /**
     * 联网工具 / 语音合成缺 Key 时给用户看的那一句。返回 null 表示 Key 齐全。
     *
     * 两个面板共用同一句（单一事实源）：过去各写一份，改一处漏一处，
     * 出现过「联网让人去模型配置里建档案、语音让人去设置里填」的互相矛盾指引。
     */
    fun deepSeekApiKeyMissingHint(): String? {
        if (resolveDeepSeekWebApiKey().isNullOrBlank()) {
            return "未找到可用的 DeepSeek API Key：在下方填 sk-...，或到「模型配置」新建一份 baseUrl 为 https://api.deepseek.com 的档案并填 Key。"
        }
        return null
    }

    fun resolveDeepSeekWebApiKey(): String? {
        val manual = getDeepSeekWebApiKey().trim()
        if (manual.isNotEmpty()) return manual
        if (!isDeepSeekWebUseProfile()) return null
        return findDeepSeekProfileForWebTools()?.apiKey?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun isDeepSeekBaseUrl(url: String): Boolean {
        val host = extractHost(url) ?: return false
        return host == DEEPSEEK_API_HOST || host.endsWith("." + DEEPSEEK_API_HOST)
    }

    private fun extractHost(url: String): String? {
        val t = url.trim()
        if (t.isEmpty()) return null
        val withScheme = if (t.contains("://")) t else "https://" + t
        return runCatching { java.net.URI(withScheme).host?.lowercase() }.getOrNull()
    }

    // ═══════════════════════════════════════════
    //  全量导出 / 导入（供 ConfigBackup 使用）
    // ═══════════════════════════════════════════

    /**
     * 导出全部「配置类」字段为 JSON。
     *
     * 为什么放在 AuthPrefs 内部而不是 ConfigBackup：加密存储的物理文件
     * （deepseek_auth_enc）密文不可跨机迁移，只能逐项经公开 API 读写。把「哪些字段要
     * 备份」的清单留在本文件，新增配置项时改这里的人顺手补上 export/import，就不必再去
     * :app 模块同步第二份键清单——历史上 LiteRT / MNN / 协议风格等字段正是这样漏掉的。
     *
     * 不含设备标识（manual_device_id / rangers_id）：它们与设备绑定，跨机复制可能触发
     * 登录风控。确有迁移需求时再单独处理。
     */
    fun exportAll(): JSONObject {
        val o = JSONObject()
        // —— 登录态 / 后端选择 ——
        o.put("token", getToken() ?: "")
        o.put("mobile", getMobile() ?: "")
        o.put("backend", getBackend().name)
        o.put("preset", getPreset() ?: "")
        o.put("setupCompleted", isSetupCompleted())
        o.put("disclaimerAck", isDisclaimerAcknowledged())
        o.put("deepseekContextWindow", getDeepSeekContextWindow())
        o.put("deepseekMaxInput", getDeepSeekMaxInput())

        // —— LiteRT 本地模型 ——
        o.put("litertModelPath", getLiteRtModelPath())
        o.put("litertBackend", getLiteRtBackend())
        o.put("litertTemperature", getLiteRtTemperature())
        o.put("litertTopK", getLiteRtTopK())
        o.put("litertTopP", getLiteRtTopP())
        o.put("litertMaxTokens", getLiteRtMaxTokens())
        o.put("litertMaxOutput", getLiteRtMaxOutput())

        // —— MNN 本地模型 ——
        o.put("mnnModelDir", getMnnModelDir())
        o.put("mnnBackend", getMnnBackend())
        o.put("mnnThreads", getMnnThreads())
        o.put("mnnMaxOutput", getMnnMaxOutput())

        // —— 工具 / 协议偏好 ——
        o.put("toolDedupEnabled", isToolDedupEnabled())
        o.put("protocolStyle", getProtocolStylePref())
        o.put("customSystemPrompt", getCustomSystemPrompt())
        o.put("customAgentMd", getCustomAgentMd())
        o.put("customCallStyle", getCustomCallStyle())
        o.put("customToolList", getCustomToolList())
        o.put("customToolParser", getCustomToolParser())
        o.put("autoTitleEnabled", isAutoTitleEnabled())

        // —— Agent 运行参数：请求超时 ——
        // 它存在 tab_bar_mode 里，理论上会被 ConfigBackup 的「全量 dump」带出去；
        // 但那条路只覆盖明文 prefs 文件，而 AuthPrefs 的公开 API 才是跨版本稳定的口径。
        // 这里显式再写一份，保证「换机 / 导入备份后超时设置不丢」。
        o.put("llmReadTimeoutSec", getLlmReadTimeoutSec())

        // —— 人设档案：多档案 + 激活 id ——
        o.put("personaActiveId", getActivePersonaId() ?: "")
        val personaArr = JSONArray()
        for (p in getPersonaProfiles()) {
            personaArr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("systemPrompt", p.systemPrompt)
                put("agentMd", p.agentMd)
                put("callStyle", p.callStyle)
                put("toolList", p.toolList)
                put("toolParser", p.toolParser)
            })
        }
        o.put("personaProfiles", personaArr)

        // —— OpenAI 兼容：多档案 ——
        o.put("openaiActiveId", getActiveOpenAIProfileId() ?: "")
        val oaArr = JSONArray()
        for (p in getOpenAIProfiles()) {
            oaArr.put(JSONObject().apply {
                put("id", p.id)
                put("model", p.model)
                put("baseUrl", p.baseUrl)
                put("apiKey", p.apiKey)
                put("temperature", p.temperature)
                put("maxOutput", p.maxOutput)
                put("contextWindow", p.contextWindow)
                put("maxInput", p.maxInput)
                put("insecureSkipVerify", p.insecureSkipVerify)
                put("reasoningEffort", p.reasoningEffort)
                put("groupName", p.groupName)
                put("useResponsesApi", p.useResponsesApi)
                // 备份也要带上：否则换机 / 恢复备份后「允许上传文档」又变回关。
                put("enableFilesUpload", p.enableFilesUpload)
            })
        }
        o.put("openaiProfiles", oaArr)

        // —— Web 自动化：多档案 + 旧格式兼容副本 ——
        // 同时写两份：webAutomationProfiles 是新格式（全部档案）；webAutomation 是旧格式
        // （只含当前激活的一份），仅为让旧版本 App 导入新备份时不至于读不出站点地址。
        val waProfiles = getWebAutomationProfiles()
        o.put("webAutomationProfiles", JSONArray().apply {
            waProfiles.forEach { p -> put(waConfigToJson(p)) }
        })
        o.put("webAutomationActiveId", getActiveWebAutomationProfileId() ?: "")
        o.put("webAutomation", waConfigToJson(getWebAutomationConfig()))

        // —— 语音（转写 / TTS）——
        o.put("audioTranscribeEnabled", isAudioTranscribeEnabled())
        o.put("audioTranscribeUrl", getAudioTranscribeUrl())
        o.put("audioTranscribeApiKey", getAudioTranscribeApiKey())
        o.put("audioTranscribeModel", getAudioTranscribeModel())
        o.put("audioTtsEnabled", isAudioTtsEnabled())
        o.put("audioTtsApiKey", getAudioTtsApiKey())
        o.put("audioUseSystemTts", isAudioUseSystemTts())
        o.put("audioTtsDeepseekVoice", getAudioTtsDeepseekVoice())
        o.put("audioTtsFilterMarkdown", isAudioTtsFilterMarkdown())
        o.put("audioTtsEndpoint", getAudioTtsEndpoint())
        o.put("audioTtsKey", getAudioTtsKey())
        o.put("audioTtsVoice", getAudioTtsVoice())
        o.put("audioTtsModel", getAudioTtsModel())
        o.put("audioTtsStyle", getAudioTtsStyle())
        return o
    }

    /**
     * 从 [exportAll] 产出的 JSON 写回配置（与 [exportAll] 互逆）。
     *
     * 未出现的键一律跳过，不改动本机现值——既兼容旧备份（缺新键），也避免把默认值
     * 硬写回去覆盖用户当前设置。token / mobile 为空视为「不覆盖」，避免导入一份未登录
     * 的配置把已有登录态清掉。
     */
    fun importAll(o: JSONObject) {
        // —— 登录态 / 后端选择 ——
        o.optString("token", "").takeIf { it.isNotEmpty() }?.let { saveToken(it) }
        o.optString("mobile", "").takeIf { it.isNotEmpty() }?.let { saveMobile(it) }
        o.optString("backend", "").takeIf { it.isNotEmpty() }?.let { name ->
            runCatching { BackendType.valueOf(name) }.getOrNull()?.let { setBackend(it) }
        }
        if (o.has("preset")) {
            val preset = o.optString("preset", "")
            if (preset.isEmpty()) clearPreset() else savePreset(preset)
        }
        if (o.has("setupCompleted")) setSetupCompleted(o.optBoolean("setupCompleted", false))
        if (o.has("disclaimerAck")) setDisclaimerAcknowledged(o.optBoolean("disclaimerAck", false))
        if (o.has("deepseekContextWindow")) saveDeepSeekContextWindow(o.optInt("deepseekContextWindow", 0))
        if (o.has("deepseekMaxInput")) saveDeepSeekMaxInput(o.optInt("deepseekMaxInput", 0))

        // —— LiteRT 本地模型 ——
        if (o.has("litertModelPath")) saveLiteRtModelPath(o.optString("litertModelPath", ""))
        if (o.has("litertBackend")) saveLiteRtBackend(o.optString("litertBackend", "CPU"))
        if (o.has("litertTemperature")) saveLiteRtTemperature(o.optDouble("litertTemperature", 0.7))
        if (o.has("litertTopK")) saveLiteRtTopK(o.optInt("litertTopK", 40))
        if (o.has("litertTopP")) saveLiteRtTopP(o.optDouble("litertTopP", 0.95))
        if (o.has("litertMaxTokens")) saveLiteRtMaxTokens(o.optInt("litertMaxTokens", 32768))
        if (o.has("litertMaxOutput")) saveLiteRtMaxOutput(o.optInt("litertMaxOutput", 4096))

        // —— MNN 本地模型 ——
        if (o.has("mnnModelDir")) saveMnnModelDir(o.optString("mnnModelDir", DEFAULT_MNN_MODEL_DIR))
        if (o.has("mnnBackend")) saveMnnBackend(o.optString("mnnBackend", "cpu"))
        if (o.has("mnnThreads")) saveMnnThreads(o.optInt("mnnThreads", 4))
        if (o.has("mnnMaxOutput")) saveMnnMaxOutput(o.optInt("mnnMaxOutput", 4096))

        // —— Agent 运行参数：请求超时 ——
        // 旧备份没有该键 → 不动本机现值（保持缺省 10 秒），符合本函数开头的约定。
        if (o.has("llmReadTimeoutSec")) saveLlmReadTimeoutSec(o.optInt("llmReadTimeoutSec", DEFAULT_LLM_READ_TIMEOUT_SEC))

        // —— 工具 / 协议偏好 ——
        if (o.has("toolDedupEnabled")) setToolDedupEnabled(o.optBoolean("toolDedupEnabled", true))
        if (o.has("protocolStyle")) setProtocolStylePref(o.optString("protocolStyle", ""))
        if (o.has("customSystemPrompt")) saveCustomSystemPrompt(o.optString("customSystemPrompt", ""))
        if (o.has("customAgentMd")) saveCustomAgentMd(o.optString("customAgentMd", ""))
        if (o.has("customCallStyle")) saveCustomCallStyle(o.optString("customCallStyle", ""))
        if (o.has("customToolList")) saveCustomToolList(o.optString("customToolList", ""))
        if (o.has("customToolParser")) saveCustomToolParser(o.optString("customToolParser", ""))
        if (o.has("autoTitleEnabled")) saveAutoTitleEnabled(o.optBoolean("autoTitleEnabled", true))

        // —— 人设档案：整体替换后恢复 active id（指向不存在档案时自动回退首份）——
        o.optJSONArray("personaProfiles")?.let { arr ->
            val list = ArrayList<PersonaProfile>()
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val imported = PersonaProfile(
                    id = p.optString("id", UUID.randomUUID().toString()),
                    name = p.optString("name", "新人设"),
                    systemPrompt = p.optString("systemPrompt", ""),
                    agentMd = p.optString("agentMd", ""),
                    callStyle = p.optString("callStyle", ""),
                    toolList = p.optString("toolList", ""),
                    toolParser = p.optString("toolParser", ""),
                )
                list.add(migratePersonaToolParser(imported))
            }
            savePersonaProfiles(list)
            val activeId = o.optString("personaActiveId", "")
            setActivePersonaId(activeId.ifEmpty { list.firstOrNull()?.id })
        }

        // —— OpenAI 兼容：多档案。整体替换后恢复 active id（活动 id 若指向不存在档案，
        // activeProfile() 会自动回退到首份，不会崩）。 ——
        o.optJSONArray("openaiProfiles")?.let { arr ->
            val profiles = mutableListOf<OpenAIProfileConfig>()
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                profiles.add(OpenAIProfileConfig(
                    id = p.optString("id", UUID.randomUUID().toString()),
                    model = p.optString("model", DEFAULT_OPENAI_MODEL),
                    baseUrl = p.optString("baseUrl", DEFAULT_OPENAI_BASE_URL),
                    apiKey = p.optString("apiKey", ""),
                    temperature = p.optDouble("temperature", DEFAULT_OPENAI_TEMPERATURE),
                    maxOutput = p.optInt("maxOutput", DEFAULT_OPENAI_MAX_TOKENS),
                    contextWindow = p.optInt("contextWindow", 0),
                    maxInput = p.optInt("maxInput", 0),
                    insecureSkipVerify = p.optBoolean("insecureSkipVerify", false),
                    reasoningEffort = p.optString("reasoningEffort", DEFAULT_OPENAI_REASONING_EFFORT),
                    // 旧备份无 groupName：给空串，由 groupNameOf() 按 baseUrl 兜底推导。
                    groupName = p.optString("groupName", ""),
                    // 旧备份无该字段 → false，导入后行为与导入前一致。
                    useResponsesApi = p.optBoolean("useResponsesApi", false),
                    enableFilesUpload = p.optBoolean("enableFilesUpload", false),
                ))
            }
            if (profiles.isNotEmpty()) {
                setActiveOpenAIProfileId(null)
                profiles.forEach { upsertOpenAIProfile(it) }
                val activeId = o.optString("openaiActiveId", "")
                setActiveOpenAIProfileId(activeId.ifEmpty { profiles.first().id })
            }
        }

        // —— Web 自动化：优先新格式（数组 + 激活 id），否则回退旧格式（单份）。 ——
        val waArr = o.optJSONArray("webAutomationProfiles")
        if (waArr != null && waArr.length() > 0) {
            val list = ArrayList<com.mcp.llm.WebAutomationConfig>(waArr.length())
            for (i in 0 until waArr.length()) {
                waArr.optJSONObject(i)?.let { list.add(waConfigFromJson(it)) }
            }
            // 整体替换而非逐份 upsert：导入语义是「还原到备份时的状态」。
            list.forEach { upsertWebAutomationProfile(it) }
            val ids = list.map { it.id }.toSet()
            getWebAutomationProfiles().filter { it.id !in ids }.forEach { deleteWebAutomationProfile(it.id) }
            val activeId = o.optString("webAutomationActiveId", "")
            setActiveWebAutomationProfileId(activeId.ifEmpty { list.firstOrNull()?.id })
        } else {
            o.optJSONObject("webAutomation")?.let { wa ->
                setWebAutomationConfig(waConfigFromJson(wa))
            }
        }

        // —— 语音 ——
        if (o.has("audioTranscribeEnabled")) saveAudioTranscribeEnabled(o.optBoolean("audioTranscribeEnabled", true))
        if (o.has("audioTranscribeUrl")) saveAudioTranscribeUrl(o.optString("audioTranscribeUrl", ""))
        if (o.has("audioTranscribeApiKey")) saveAudioTranscribeApiKey(o.optString("audioTranscribeApiKey", ""))
        if (o.has("audioTranscribeModel")) saveAudioTranscribeModel(o.optString("audioTranscribeModel", ""))
        if (o.has("audioTtsEnabled")) saveAudioTtsEnabled(o.optBoolean("audioTtsEnabled", true))
        if (o.has("audioTtsApiKey")) saveAudioTtsApiKey(o.optString("audioTtsApiKey", ""))
        if (o.has("audioUseSystemTts")) saveAudioUseSystemTts(o.optBoolean("audioUseSystemTts", false))
        if (o.has("audioTtsDeepseekVoice")) saveAudioTtsDeepseekVoice(o.optString("audioTtsDeepseekVoice", DEFAULT_DEEPSEEK_TTS_VOICE))
        if (o.has("audioTtsFilterMarkdown")) saveAudioTtsFilterMarkdown(o.optBoolean("audioTtsFilterMarkdown", true))
        if (o.has("audioTtsEndpoint")) saveAudioTtsEndpoint(o.optString("audioTtsEndpoint", ""))
        if (o.has("audioTtsKey")) saveAudioTtsKey(o.optString("audioTtsKey", ""))
        if (o.has("audioTtsVoice")) saveAudioTtsVoice(o.optString("audioTtsVoice", ""))
        if (o.has("audioTtsModel")) saveAudioTtsModel(o.optString("audioTtsModel", ""))
        if (o.has("audioTtsStyle")) saveAudioTtsStyle(o.optString("audioTtsStyle", ""))
    }

    companion object {
        /** UI 层注册的「登录态失效」回调。只允许一个订阅者（就是主界面）。 */
        @Volatile
        private var onAuthExpired: (() -> Unit)? = null

        fun setOnAuthExpired(cb: (() -> Unit)?) {
            onAuthExpired = cb
        }

        private const val LEGACY_FILE    = "deepseek_auth"      // 旧版明文文件（仅用于迁移检测）
        private const val ENCRYPTED_FILE = "deepseek_auth_enc" // 新加密文件
        private const val KEY_OPENAI_PROFILES_JSON = "openai_profiles_json_v1"
        private const val KEY_AUTO_TITLE_ENABLED = "openai_auto_title_enabled"
        private const val KEY_OPENAI_ACTIVE_ID = "openai_active_profile_id"
        private const val KEY_TOKEN  = "token"
        private const val KEY_MOBILE = "mobile"
        private const val KEY_MANUAL_DEVICE_ID = "manual_device_id"
        private const val KEY_PRESET = "preset_selected"
        private const val KEY_SETUP_COMPLETED = "setup_completed"
        private const val KEY_DISCLAIMER_ACK = "disclaimer_ack"

        /** 进程内唯一实例（见 sharedPrefs）。 */
        @Volatile private var cachedPrefs: SharedPreferences? = null

        private val PREFS_LOCK = Any()

        // —— LLM 后端 / OpenAI 兼容配置 ——
        private const val KEY_BACKEND            = "llm_backend"
    // LiteRT 本地模型后端
        private const val KEY_LITERT_MODEL_PATH = "litert_model_path"
        private const val KEY_LITERT_BACKEND = "litert_backend"
        private const val KEY_LITERT_TEMPERATURE = "litert_temperature"
        private const val KEY_LITERT_TOP_K = "litert_top_k"
        private const val KEY_LITERT_TOP_P = "litert_top_p"
    private const val KEY_LITERT_MAX_TOKENS = "litert_max_tokens"
    private const val KEY_LITERT_MAX_OUTPUT = "litert_max_output"
    // MNN 本地模型后端
    private const val KEY_MNN_MODEL_DIR = "mnn_model_dir"
    private const val KEY_MNN_BACKEND = "mnn_backend"
    private const val KEY_MNN_THREADS = "mnn_threads"
    private const val KEY_MNN_MAX_OUTPUT = "mnn_max_output"
    /** MNN 模型默认目录（共享存储，MNN Chat 与 mcp 都能读）。 */
    private const val DEFAULT_MNN_MODEL_DIR = "/storage/emulated/0/Models/Qwen3.5-4B-MNN"
    private const val KEY_TOOL_DEDUP_ENABLED = "tool_call_dedup_enabled"
    private const val KEY_PROTOCOL_STYLE = "protocol_style"
        private const val KEY_CUSTOM_SYSTEM_PROMPT = "custom_system_prompt"
        private const val KEY_CUSTOM_AGENT_MD = "custom_agent_md"
        private const val KEY_CUSTOM_CALL_STYLE = "custom_call_style"
        private const val KEY_CUSTOM_TOOL_LIST = "custom_tool_list"
        private const val KEY_CUSTOM_TOOL_PARSER = "custom_tool_parser"
        // —— 人设档案（多档案集合）——
        private const val KEY_PERSONA_PROFILES_JSON = "persona_profiles_json_v1"
        private const val KEY_PERSONA_ACTIVE_ID = "persona_active_id"
            private const val KEY_DEEPSEEK_CONTEXT_WINDOW = "deepseek_context_window"
        private const val KEY_DEEPSEEK_MAX_INPUT      = "deepseek_max_input"
        private const val KEY_OPENAI_API_KEY     = "openai_api_key"
        private const val KEY_OPENAI_BASE_URL    = "openai_base_url"
        private const val KEY_OPENAI_MODEL       = "openai_model"
        private const val KEY_OPENAI_TEMPERATURE = "openai_temperature"
        private const val KEY_OPENAI_MAX_TOKENS  = "openai_max_tokens"
        private const val KEY_OPENAI_INSECURE_SKIP_VERIFY = "openai_insecure_skip_verify"
        private const val KEY_OPENAI_REASONING_EFFORT = "openai_reasoning_effort"

        /** 设置页「请求超时(秒)」的键名（存 tab_bar_mode）；0 = 沿用客户端默认 300 秒。 */
        const val PREF_LLM_READ_TIMEOUT_SEC = "llm_read_timeout_sec"

        /**
         * 「请求超时(秒)」缺省值。
         *
         * 选 10 秒的依据：实测中转网关的首字节要 6~11 秒才到，而真挂住的连接
         * 通常一个字节都不来——10 秒足够放过「慢」，又能让「死」早点暴露。
         * 用户可在设置页改（0 = 回退客户端默认 300 秒）。
         */
        const val DEFAULT_LLM_READ_TIMEOUT_SEC = 10

        // —— Web 自动化后端配置（整份 JSON 持久化）——
        // 旧键：单份配置（v1）。保留常量只为**迁移读取**，新代码一律走下面的多档案。
        private const val KEY_WA_CONFIG_JSON = "wa_config_json_v1"
        // 多档案：数组 + 当前激活 id，与 OpenAI 档案（KEY_OPENAI_PROFILES_JSON / _ACTIVE_ID）同构
        private const val KEY_WA_PROFILES_JSON = "wa_profiles_json_v1"
        private const val KEY_WA_ACTIVE_ID = "wa_active_profile_id"

        // —— 语音配置（转写 / TTS）——
        private const val KEY_AUDIO_TRANSCRIBE_ENABLED = "audio_transcribe_enabled"
        private const val KEY_AUDIO_TRANSCRIBE_URL     = "audio_transcribe_url"
        private const val KEY_AUDIO_TRANSCRIBE_API_KEY = "audio_transcribe_api_key"
        private const val KEY_AUDIO_TRANSCRIBE_MODEL   = "audio_transcribe_model"
        private const val KEY_AUDIO_TTS_ENABLED        = "audio_tts_enabled"
        private const val KEY_AUDIO_USE_SYSTEM_TTS     = "audio_use_system_tts"
        private const val KEY_AUDIO_TTS_DEEPSEEK_VOICE  = "audio_tts_deepseek_voice"
        private const val KEY_AUDIO_TTS_FILTER_MARKDOWN = "audio_tts_filter_markdown"
        // 语音合成通用入口：端点 URL（协议按 host 判定）+ 专用 Key/音色/模型/风格指令。
        // 旧键 KEY_AUDIO_TTS_DEEPSEEK_VOICE 只作读时兜底（见 getAudioTtsVoice）。
        private const val KEY_AUDIO_TTS_ENDPOINT = "audio_tts_endpoint"
        private const val KEY_AUDIO_TTS_KEY      = "audio_tts_key"
        private const val KEY_AUDIO_TTS_VOICE    = "audio_tts_voice"
        private const val KEY_AUDIO_TTS_MODEL    = "audio_tts_model"
        private const val KEY_AUDIO_TTS_STYLE    = "audio_tts_style"
        private const val KEY_DS_WEB_TOOLS_ENABLED = "ds_web_tools_enabled"
        private const val KEY_DS_WEB_USE_PROFILE   = "ds_web_use_profile"
        // DeepSeek OpenAI 兼容 Key（api.deepseek.com 的 /v1/tools/*）。联网工具与语音合成共用这一个键。
        private const val KEY_DS_API_KEY           = "ds_web_api_key"

        // 已弃用：语音合成曾经单独存的键，只在启动迁移里读一次（见 migrateLegacyTtsApiKey）。
        private const val KEY_AUDIO_TTS_API_KEY_LEGACY = "audio_tts_api_key"

        /** DeepSeek 原生 TTS 默认音色（女声）。 */
        const val DEFAULT_DEEPSEEK_TTS_VOICE = "stella"

        /** DeepSeek 原生 TTS 基础地址与端点。 */
        const val DEEPSEEK_TTS_BASE_URL = "https://api.deepseek.com"
        const val DEEPSEEK_TTS_PATH = "/v1/tools/tts"

        // ── 语音合成协议分支（判定只看端点 URL 的 host）──────────────────

        /** DeepSeek 原生私有扁平体（text / voice_id / format / filter_markdown）。 */
        const val TTS_PROTOCOL_DEEPSEEK = "deepseek"

        /** MiMo（小米）chat 方言：TTS 走 /chat/completions，没有 /audio/speech。 */
        const val TTS_PROTOCOL_MIMO = "mimo"

        /** 通用 OpenAI 标准：POST /v1/audio/speech，返回裸音频字节。 */
        const val TTS_PROTOCOL_OPENAI = "openai"

        const val MIMO_API_HOST = "api.xiaomimimo.com"

        /**
         * 各协议用的鉴权头名（**按分支各发一条**，不由两个头同时兜底）。
         *
         * MiMo 的文档主推 `api-key: <key>`，DeepSeek 与标准 OpenAI 一律 `Authorization: Bearer`。
         * 两个都发能跑，但每个请求多背一条几千字节的冗余头，而收益只是「万一」——
         * 鉴权失败是 401，一眼就能看出来，不需要用冗余去兜。
         *
         * 单一事实源：`postSpeech`（落盘路径）与 `TtsStreamPlayer`（流式路径）都从这里取，
         * 避免两条路径各写一份之后只改了一边。
         */
        fun ttsAuthHeaderName(protocol: String): String = when (protocol) {
            TTS_PROTOCOL_MIMO -> "api-key"
            else -> "Authorization"
        }

        /**
         * 鉴权头的值。
         *
         * 只有 `Authorization` 需要带 `Bearer ` 前缀；`api-key` 是裸 Key。
         * 这一处也是两条请求路径（落盘 / 流式）共用的唯一口径。
         */
        fun ttsAuthHeaderValue(protocol: String, apiKey: String): String =
            if (protocol == TTS_PROTOCOL_MIMO) apiKey else "Bearer " + apiKey
        const val MIMO_TTS_DEFAULT_MODEL = "mimo-v2.5-tts"
        const val MIMO_TTS_DEFAULT_VOICE = "冰糖"

        /** MiMo 预置音色（文档「预置音色列表」）。mimo_default 因集群而异，不列。 */
        val MIMO_TTS_VOICES = listOf("冰糖", "茉莉", "苏打", "白桦", "Mia", "Chloe", "Milo", "Dean")

        /** DeepSeek 原生 TTS 音色。 */
        val DEEPSEEK_TTS_VOICES = listOf("stella", "tide")

        /**
         * 按协议给出音色白名单；返回空集合 = 该协议不设白名单。
         *
         * 通用 OpenAI 分支刻意留空：各家自定义音色名（alloy/echo/nova/自建克隆音色 ID）
         * 差异太大，硬编一个表只会把用户合法可用的音色挡掉。
         */
        fun ttsVoiceWhitelist(protocol: String): List<String> = when (protocol) {
            TTS_PROTOCOL_DEEPSEEK -> DEEPSEEK_TTS_VOICES
            TTS_PROTOCOL_MIMO -> MIMO_TTS_VOICES
            else -> emptyList()
        }
        const val OPENAI_TTS_DEFAULT_VOICE = "alloy"

        /**
         * 按端点 URL 判协议。空或解析不出 host → DeepSeek 原生（与改造前一致，
         * 老用户什么都不填时行为不变）。host 不认识 → 通用 OpenAI 分支。
         */
        fun audioTtsProtocolOf(endpoint: String): String {
            val host = hostOfUrl(endpoint) ?: return TTS_PROTOCOL_DEEPSEEK
            return when {
                host == DEEPSEEK_API_HOST || host.endsWith("." + DEEPSEEK_API_HOST) -> TTS_PROTOCOL_DEEPSEEK
                host == MIMO_API_HOST || host.endsWith("." + MIMO_API_HOST) -> TTS_PROTOCOL_MIMO
                else -> TTS_PROTOCOL_OPENAI
            }
        }

        /**
         * 端点 → 实际请求地址。允许只填网关根（https://host 或 https://host/v1），
         * 也允许直接填完整端点（已以协议后缀结尾则原样使用）。
         */
        fun audioTtsRequestUrl(endpoint: String): String {
            val t = endpoint.trim().trimEnd('/')
            if (t.isEmpty()) return DEEPSEEK_TTS_BASE_URL + DEEPSEEK_TTS_PATH
            return when (audioTtsProtocolOf(t)) {
                TTS_PROTOCOL_DEEPSEEK ->
                    if (t.endsWith("/tools/tts")) t
                    else if (t.endsWith("/v1")) "$t/tools/tts"
                    else "$t/v1/tools/tts"
                TTS_PROTOCOL_MIMO ->
                    if (t.endsWith("/chat/completions")) t else "$t/chat/completions"
                else ->
                    if (t.endsWith("/audio/speech")) t
                    else if (t.endsWith("/v1")) "$t/audio/speech"
                    else "$t/v1/audio/speech"
            }
        }

        /** 各协议默认音色。 */
        fun defaultTtsVoiceFor(protocol: String): String = when (protocol) {
            TTS_PROTOCOL_DEEPSEEK -> DEFAULT_DEEPSEEK_TTS_VOICE
            TTS_PROTOCOL_MIMO -> MIMO_TTS_DEFAULT_VOICE
            else -> OPENAI_TTS_DEFAULT_VOICE
        }

        /** 协议显示名（设置页状态行用）。 */
        fun ttsProtocolLabel(protocol: String): String = when (protocol) {
            TTS_PROTOCOL_DEEPSEEK -> "DeepSeek 原生 /v1/tools/tts"
            TTS_PROTOCOL_MIMO -> "MiMo chat 方言 /chat/completions"
            else -> "OpenAI 通用 /v1/audio/speech"
        }

        /** 从 URL 取 host（容错：允许不带 scheme，允许带端口/路径）。 */
        private fun hostOfUrl(url: String): String? {
            val t = url.trim()
            if (t.isEmpty()) return null
            val withScheme = if (t.contains("://")) t else "https://" + t
            return runCatching { java.net.URI(withScheme).host?.lowercase() }.getOrNull()
        }
        const val DEEPSEEK_API_BASE_URL = "https://api.deepseek.com"
        const val DEEPSEEK_API_HOST = "api.deepseek.com"
        const val DEEPSEEK_SEARCH_PATH = "/v1/tools/search"
        const val DEEPSEEK_FETCH_PATH  = "/v1/tools/fetch"

        const val DEFAULT_OPENAI_BASE_URL    = "https://api.openai.com/v1"
        const val DEFAULT_OPENAI_MODEL       = "gpt-4o"
        const val DEFAULT_OPENAI_TEMPERATURE = 0.7
        // 思考型模型（DeepSeek/hy3）的 max_tokens 限制「思考+正文」合计输出 token；
        // 4096 在长思考时会把正文挤成 0，默认提到 16384 留足正文额度（用户可在设置中改）。
        const val DEFAULT_OPENAI_MAX_TOKENS  = 16384
        // 上下文窗口（tokens）：0 表示「不覆盖、按模型表解析」（见 ContextCompactor.contextWindowFor）。
        // 默认给1M 是因为 DeepSeek 后端的模型窗口普遍远大于此，填 0 会让看板按小窗口算，
        // 压缩阈值跟着偏小，表现为「上下文还没满就开始压缩」。用户可在设置里改。
        const val DEFAULT_OPENAI_CONTEXT_WINDOW = 1048576
        // 最大输入（tokens）：压缩触发阈值 = min(窗口 × ratio, 窗口 − 输出 − headroom, 该值)，
        // 见 ContextCompactor.thresholdTokens。三项取小，所以这一项是「兜底上限」。
        //
        // ⚠️ 别为了省钱把它压低。曾试过 393216（384K），看着每轮便宜 40%，实际是自残：
        // 上下文被压小 → 模型记不住现场 → 重新 read_file / 重新跑命令 → 工具往返变多，
        // 净成本反而上升，而且任务容易走回头路。
        //
        // 655360 是「够装下一个大项目现场」的量级。真要省钱，去减少每轮的工具输出量，
        // 不是砍上下文容量。用户仍可在设置页按自己的模型调小。
        //
        // 注意：只对**新建的 profile** 生效；已有 profile 里存的值优先。
        const val DEFAULT_OPENAI_MAX_INPUT = 655360
        val DEFAULT_OPENAI_REASONING_EFFORT = com.mcp.llm.ReasoningEffort.DEFAULT_LEVEL

        /** 分组显示名兜底：baseUrl 为空（或推导不出域名）时用。 */
        const val DEFAULT_OPENAI_GROUP_NAME = "未设置 API"

        /** 服务端枚举中表示「不开思考」的值；由聊天页「深度思考」开关决定，不进入设置页档位。 */
        val REASONING_EFFORT_NONE = com.mcp.llm.ReasoningEffort.NONE

        /** 用户可选的思考强度档位（4 档）；事实源见 [com.mcp.llm.ReasoningEffort.LEVELS]。 */
        val REASONING_EFFORT_LEVELS = com.mcp.llm.ReasoningEffort.LEVELS.toSet()
    }
}

/**
 * 主机名 → 供应商友好名（纯函数，供单测直接调用）。
 *
 * 为什么独立于 AuthPrefs：后者要 Context，JVM 单测里造不出来；
 * 而这张映射表是「供应商/模型」展示口径的核心，必须能被测试锁住。
 * 未识别的主机名原样返回 —— 仍比空串有用，用户可在分组头重命名覆盖。
 */
internal fun providerNameOfHost(host: String): String = when {
    "sensenova" in host -> "商汤"
    "dashscope" in host || "aliyuncs" in host || "bailian" in host -> "阿里百炼"
    "siliconflow" in host -> "硅基流动"
    "volces" in host || "volcengine" in host || "ark.cn-" in host -> "火山方舟"
    "openrouter" in host -> "OpenRouter"
    "deepseek" in host -> "DeepSeek"
    "openai.com" in host -> "OpenAI"
    "bigmodel" in host || "zhipu" in host -> "智谱"
    "anthropic" in host -> "Anthropic"
    "mimo" in host -> "小米"
    else -> host
}
