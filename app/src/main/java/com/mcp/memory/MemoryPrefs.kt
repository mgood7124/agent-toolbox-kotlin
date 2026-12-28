package com.mcp.memory

import android.content.Context
import com.mcp.deepseek.AuthPrefs
import com.mcp.deepseek.OpenAIProfileConfig

/**
 * 记忆库的配置持久化 —— **只管取值，不做裁决**。
 *
 * 职责边界（重构后刻意收窄）：这里回答「配置是什么」，
 * 「这份配置能不能用 / 该不该发请求」统一由 [com.mcp.memory.MemoryEmbedding.embed] 判。
 * 历史上两边各推一遍，改一边忘一边，就出现了「状态行说本地、日志里在打远端 404」。
 * 唯一的例外是 [remoteBroken] / [brokenReason]：它们只是把「必要条件」写下来，
 * 供界面状态行与 embed() **共用同一份判据**，而不是各自 new 一套 if。
 *
 * 全部落在普通 SharedPreferences（`tab_bar_mode`）里，与设置页其它开关同一份 ——
 * 只有凭据走 AuthPrefs 的加密存储，这里存的都是「用哪个档案、维度多少」这类非敏感值。
 *
 * 关于嵌入配置的两个刻意选择：
 *  1. **复用已有的 OpenAI 兼容档案**而不是让用户再填一遍 baseUrl / key：
 *     用户已经为对话配好了网关，嵌入极可能就在同一台机器上（Ollama / vLLM / 官方 OpenAI）。
 *  2. **模型名与维度必须显式给**：`/v1/embeddings` 的模型名不可猜（text-embedding-3-small
 *     与 bge-m3 的维度、语义空间完全不同），而维度一旦猜错，余弦相似度会算出
 *     「有分数但完全无意义」的结果。所以宁可让用户填，也不自动探测后静默采用。
 */
object MemoryPrefs {

    private const val PREF_FILE = "tab_bar_mode"

    /** 记忆库总开关：关掉后不再往提示词注入记忆索引，工具也拒绝写入。 */
    private const val KEY_ENABLED = "memory_enabled"

    /** 会话开始时自动注入记忆索引。 */
    private const val KEY_INJECT = "memory_inject"
    private const val KEY_PROFILE_ID = "memory_embed_profile_id"
    private const val KEY_MODEL = "memory_embed_model"
    private const val KEY_DIM = "memory_embed_dim"
    private const val KEY_BASE_URL = "memory_embed_base_url"
    private const val KEY_API_KEY = "memory_embed_api_key"
    private const val KEY_LAST_PROVIDER = "memory_embed_last_provider"

    private const val KEY_BACKEND = "memory_embed_backend"

    // ── 每日回忆 ──
    /** 每天打开 App 时自动回忆一次（任务由记忆页触发，不依赖系统后台权限）。 */
    private const val KEY_RECALL_AUTO = "memory_recall_auto"
    /** 回忆用的模型档案 id；空 = 跟随当前激活档案。 */
    private const val KEY_RECALL_PROFILE = "memory_recall_profile_id"
    private const val KEY_RECALL_LAST_DATE = "memory_recall_last_date"
    private const val KEY_RECALL_LAST_DETAIL = "memory_recall_last_detail"

    /**
     * 端侧神经模型的池名。
     *
     * 带上模型代号（zh-v1.5）与维度无关的标记：换模型 = 换池，旧向量自动作废并提示重建。
     * 它与 [com.mcp.core.memory.LocalHasher.PROVIDER]、远端 `embedding:模型@端点` 三者互不通用。
     */
    const val NEURAL_PROVIDER = "neural:bge-small-zh-v1.5-int8"

    /**
     * 嵌入后端。
     *
     * ⚠️ 这两个值**只描述「向量怎么算」**，不是「事实真源在哪」。
     * 仓库里曾同时存在过「本地兜底向量 vs 远端网关」与「本地索引 vs 数据库」两条互不相干的
     * local/remote 语义，结果状态行说本地、日志里还在打「嵌入失败: HTTP 404」——
     * 用户看到的和实际发生的是两件事。现在统一口径：
     *  - 事实真源永远是本地 JSON 库 + BM25（见 [com.mcp.core.memory.MemoryStore]）；
     *  - 这里的 local/remote 只决定**向量**由谁算，留在 local 就只剩纯关键词检索；
     *  - 「要不要接外部索引 / 数据库」是另一个维度（尚未实现），不塞进这个字段。
     */
    /**
     * 嵌入后端三选一：
     *  - [BACKEND_LOCAL]  本地哈希向量（默认）：零配置、零包体、离线。能解决「同族写法」，不做同义推断；
     *  - [BACKEND_NEURAL] 端侧神经模型（ONNX + bge-small-zh）：真语义，模型按需下载 ~24MB；
     *  - [BACKEND_REMOTE] 本机/自建网关的 `/v1/embeddings`：给已经跑着 Ollama 之类服务的人。
     */
    const val BACKEND_LOCAL = "local"
    const val BACKEND_NEURAL = "neural"
    const val BACKEND_REMOTE = "remote"

    private fun sp(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = sp(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        sp(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun shouldInject(context: Context): Boolean = sp(context).getBoolean(KEY_INJECT, true)

    fun setInject(context: Context, inject: Boolean) {
        sp(context).edit().putBoolean(KEY_INJECT, inject).apply()
    }

    /**
     * 嵌入后端。
     *
     * **默认 local**：记忆是本地能力，不该要求用户去某个聊天供应商开 `/v1/embeddings`——
     * 绝大多数对话供应商根本不提供这个端点。本地哈希向量（[com.mcp.core.memory.LocalHasher]）
     * 零依赖、零包体、离线可用，配合 BM25 已经能覆盖「换个说法就搜不到」的主要场景。
     * 需要更强语义时再切 remote，接 Ollama / LM Studio 这类本地网关。
     */
    fun backend(context: Context): String {
        val raw = sp(context).getString(KEY_BACKEND, null)
        // remote（本机网关）通道已从 UI 与运行时移除：老配置里残留的 "remote" 一律按 local 处理，
        // 否则状态行会继续显示「本机网关 · xxx」而那个端点根本不会再有请求 —— 用户看到的与实际不一致。
        return when (raw) {
            BACKEND_NEURAL -> BACKEND_NEURAL
            BACKEND_REMOTE -> BACKEND_LOCAL
            else -> BACKEND_LOCAL
        }
    }

    /** 端侧神经模型（ONNX）通道是否选中。 */
    fun isNeural(context: Context): Boolean = backend(context) == BACKEND_NEURAL

    /**
     * 纠正「后端是 remote、却根本发不出请求」的存量配置（幂等，可重复调用）。
     *
     * 历史教训（写在这里免得再走一遍）：
     *  1. 本字段是升级后新加的，第一版按「配过远端模型名」猜用户想用远端，而那个模型名本来就
     *     是旧版本自动从聊天档案抄进来的 → 打开一次配置弹窗就把 backend=remote 落了盘；
     *  2. 第二版改成按模型名启发式**反向降级**，于是「真的填了 bge-m3 但网关没开」这种合法配置
     *     会被默默改成 local：状态行显示「本地」，用户以为自己用的是网关 —— 比报错更难排查。
     *
     * 现在的口径：只判**必要条件**，不做任何猜测性改写。
     *  - 后端是 local → 直接 false（远端字段此刻不参与计算，留着无妨）；
     *  - 后端是 remote 但既没有手填端点、也没有可用档案的 baseUrl → 配置不可用，清掉遗留池名，
     *    但**不动**用户的模型名（那是他填的，不是我们该替他决定的）。
     *
     * @return 是否发生了迁移（界面上可以据此提示一句）
     */
    fun migrateLegacyRemote(context: Context): Boolean {
        val raw = sp(context).getString(KEY_BACKEND, null)
        // 缺键视为 local：本地是默认值，缺键就是没选过远端。
        val remote = raw == BACKEND_REMOTE
        if (!remote) return false
        // 判据只看「发不发得出去」：手填端点或档案 baseUrl，二者有其一就够。
        val base = sp(context).getString(KEY_BASE_URL, "")?.trim().orEmpty()
        val profileBase = profile(context)?.baseUrl?.trim().orEmpty()
        val hasEndpoint = (base.isNotEmpty() && embeddingsEndpoint(base) != null) ||
            (profileBase.isNotEmpty() && embeddingsEndpoint(profileBase) != null)
        if (hasEndpoint) return false
        // 走到这里 = remote 但没有任何可用端点：这份配置永远是坏的，清掉池名免得状态行继续骗人。
        // 保留 KEY_MODEL —— 模型名是用户填的，端点补上后还要用。
        // commit() 而不是 apply()：迁移**必须**在返回前落盘，否则紧接着读到的还是旧值。
        sp(context).edit()
            .remove(KEY_LAST_PROVIDER)
            .commit()
        return true
    }

    fun setBackend(context: Context, value: String) {
        val v = when (value) {
            BACKEND_NEURAL -> BACKEND_NEURAL
            BACKEND_REMOTE -> BACKEND_REMOTE
            else -> BACKEND_LOCAL
        }
        sp(context).edit().putString(KEY_BACKEND, v).apply()
    }

    fun isRemote(context: Context): Boolean = backend(context) == BACKEND_REMOTE

    // ── 每日回忆配置 ──

    fun recallAuto(context: Context): Boolean = sp(context).getBoolean(KEY_RECALL_AUTO, false)

    fun setRecallAuto(context: Context, enabled: Boolean) {
        sp(context).edit().putBoolean(KEY_RECALL_AUTO, enabled).apply()
    }

    /** 回忆用的模型档案 id；空表示跟随当前激活档案。 */
    fun recallProfileId(context: Context): String =
        sp(context).getString(KEY_RECALL_PROFILE, "") ?: ""

    fun setRecallProfileId(context: Context, id: String) {
        sp(context).edit().putString(KEY_RECALL_PROFILE, id).apply()
    }

    /** 本地日期 yyyy-MM-dd，用于「今天是否已回忆」的幂等判断。 */
    fun recallLastDate(context: Context): String =
        sp(context).getString(KEY_RECALL_LAST_DATE, "") ?: ""

    fun markRecalled(context: Context, date: String, detail: String) {
        sp(context).edit().putString(KEY_RECALL_LAST_DATE, date)
            .putString(KEY_RECALL_LAST_DETAIL, detail).apply()
    }

    fun recallLastDetail(context: Context): String =
        sp(context).getString(KEY_RECALL_LAST_DETAIL, "") ?: ""

    /**
     * remote 但缺必要条件（没有模型名或没有端点）：**配置本身是坏的**，不是「网关刚好挂了」。
     *
     * 为什么要单独判：界面与日志都必须能区分「我们没配好」和「对端 5xx」。
     * 之前两种情形共用一句「嵌入失败」，用户看着 404 日志完全不知道是自己少填了一格。
     * [com.mcp.memory.MemoryEmbedding.embed] 据此**根本不发请求**，
     * 也就不会再有「状态行说本地、日志里在打 404」的错位。
     */
    fun remoteBroken(context: Context): Boolean = isRemote(context) && !isConfigured(context)

    /** [remoteBroken] 为真时，具体缺什么（给用户看的一句话，直接拼进提示里）。 */
    fun brokenReason(context: Context): String = when {
        !isRemote(context) -> "当前不是网关模式"
        model(context).isBlank() -> "缺嵌入模型名"
        resolveEndpoint(context) == null -> "档案里没有可用的 Base URL，也没手填端点"
        else -> "配置不完整"
    }

    /** 选中的 OpenAI 兼容档案 id；空表示「用当前激活档案」。 */
    fun profileId(context: Context): String =
        sp(context).getString(KEY_PROFILE_ID, "") ?: ""

    fun setProfileId(context: Context, id: String) {
        sp(context).edit().putString(KEY_PROFILE_ID, id).apply()
    }

    /**
     * 嵌入模型名。
     *
     * 留空时**自动取所选档案里配的模型名** —— 用户已经把模型档案填好了，再让他抄一遍模型名是纯负担；
     * 而「档案模型名 ≠ 嵌入模型名」只在自建网关里发生，那种情形由高级项显式覆盖。
     */
    fun model(context: Context): String {
        val explicit = sp(context).getString(KEY_MODEL, "") ?: ""
        if (explicit.isNotBlank()) return explicit.trim()
        // 本地模式下没有「嵌入模型名」这回事：从聊天档案借来的名字只会在状态行上误导用户
        // （截图里的「本机网关 · deepseek-v4.1-flash」就是这么来的）。
        if (!isRemote(context)) return ""
        return profile(context)?.model?.trim().orEmpty()
    }

    fun setModel(context: Context, model: String) {
        sp(context).edit().putString(KEY_MODEL, model.trim()).apply()
    }

    /** 期望维度；0 表示「不校验，按返回长度自动定池」。绝大多数情况应当保持 0。 */
    fun dim(context: Context): Int = sp(context).getInt(KEY_DIM, 0)

    fun setDim(context: Context, dim: Int) {
        sp(context).edit().putInt(KEY_DIM, dim.coerceIn(0, 8192)).apply()
    }

    /** 端点覆盖（留空则从档案 baseUrl 推导 `/embeddings`）。 */
    fun baseUrlOverride(context: Context): String =
        sp(context).getString(KEY_BASE_URL, "") ?: ""

    fun setBaseUrlOverride(context: Context, url: String) {
        sp(context).edit().putString(KEY_BASE_URL, url.trim()).apply()
    }

    fun apiKeyOverride(context: Context): String =
        sp(context).getString(KEY_API_KEY, "") ?: ""

    fun setApiKeyOverride(context: Context, key: String) {
        sp(context).edit().putString(KEY_API_KEY, key.trim()).apply()
    }

    /**
     * 最近一次成功嵌入用的池名（`provider`）。
     *
     * 它决定的不是「现在用哪个模型」，而是「哪些旧向量还能参与比较」。
     * 和当前配置算出的 provider 不一致时，[MemoryHub.search] 会跳过所有旧向量，
     * 界面据此提示「向量已过期，请重建」。
     */
    fun lastProvider(context: Context): String =
        sp(context).getString(KEY_LAST_PROVIDER, "") ?: ""

    fun setLastProvider(context: Context, provider: String) {
        sp(context).edit().putString(KEY_LAST_PROVIDER, provider).apply()
    }

    /**
     * 配置是否足够发起一次嵌入调用。
     *
     * 本地后端**永远可用**（纯计算，没有端点/Key 这些会缺的东西）—— 这也是把本地设为默认的另一个理由：
     * 「没配置 → 没有向量 → 检索退化」这条失败链，在本地模式下根本不存在。
     */
    fun isConfigured(context: Context): Boolean = when {
        // 本地哈希与端侧神经模型都不依赖任何外部配置（神经模型只依赖「模型文件下没下」，
        // 那个由 :embed 的 EmbeddingModelStore 判，不在这里）。
        !isRemote(context) -> true
        else -> model(context).isNotBlank() && resolveEndpoint(context) != null
    }

    /** 解析出的实际端点（含协议补全）。空表示档案里没有可用 baseUrl。 */
    fun resolveEndpoint(context: Context): String? {
        val base = baseUrlOverride(context).ifBlank { profile(context)?.baseUrl.orEmpty() }
        return embeddingsEndpoint(base)
    }

    /** 解析出的 API Key（覆盖值优先，其次取档案 key；本地服务可空）。 */
    fun resolveApiKey(context: Context): String {
        val override = apiKeyOverride(context)
        if (override.isNotBlank()) return override
        return profile(context)?.apiKey.orEmpty()
    }

    /** 生效的档案：显式选的优先，否则用当前激活档案。 */
    fun profile(context: Context): OpenAIProfileConfig? {
        val auth = AuthPrefs(context.applicationContext)
        val id = profileId(context)
        val all = runCatching { auth.getOpenAIProfiles() }.getOrDefault(emptyList())
        if (id.isNotBlank()) all.firstOrNull { it.id == id }?.let { return it }
        val activeId = runCatching { auth.getActiveOpenAIProfileId() }.getOrNull()
        return all.firstOrNull { it.id == activeId } ?: all.firstOrNull()
    }

    /**
     * 向量池名：换模型 / 换端点 / 换后端（本地↔远端）都等于换池，旧向量不得与新查询向量比较。
     *
     * 本地池名用 `local-hash-v1` 这个固定前缀：把算法版本写进池名，将来升级切分规则时
     * 旧向量会自动被判为过期并重算，不需要额外的迁移代码。
     */
    fun providerOf(context: Context): String {
        if (isNeural(context)) return NEURAL_PROVIDER
        if (!isRemote(context)) return com.mcp.core.memory.LocalHasher.PROVIDER
        val model = model(context).ifBlank { "(unset)" }
        val endpoint = resolveEndpoint(context) ?: "(unset)"
        return "embedding:" + model + "@" + endpoint
    }

    /**
     * **实际**会产出的向量池名 —— 与 [com.mcp.memory.MemoryEmbedding.embed] 的裁决保持一致。
     *
     * 与 [providerOf] 的区别正是这里曾经出过的故障：providerOf 回答「配置**想用**哪个池」，
     * 而 neural 后端在端侧模型没下载 / 加载失败时会**静默降级**成 local-hash（这是刻意的，
     * 记忆的核心承诺是「永远能检索」）。于是重建与检索都拿着「想用的池名」去比
     * 「实际存进去的池名」，一条都对不上：
     *  - 检索时向量条目全被跳过 → 静默退化成纯 BM25，界面却显示「端侧模型」；
     *  - rebuild 认为整库过期 → 每次重算整库，而重算结果还是 hash，永远不合格。
     *
     * 这里按「文件在盘上 / 运行时就绪」预测本次会走哪条，判据与 embed() 一一对应。
     *
     * ⚠️ 只用于**预测**（重建该重算哪些、状态行该报什么）。检索侧不要用它猜池名 ——
     * [com.mcp.memory.MemoryEmbedding.embedQueryWithProvider] 已经把「这次实际用了哪个池」
     * 一起返回，拿真值比才不会有第二次错配。
     */
    fun activeProvider(context: Context): String {
        if (isNeural(context)) {
            val filesDir = context.applicationContext.filesDir
            // isReady（会话已建）比 isReady(files)（文件在盘上）更强；先看它可省一次 stat。
            // 文件在盘上但加载失败属于「本机异常」，此时 embed() 会降级，这里也如实报 hash。
            val usable = com.mcp.embed.EmbeddingRuntime.isReady ||
                com.mcp.embed.EmbeddingModelStore.isReady(filesDir)
            return if (usable) NEURAL_PROVIDER else com.mcp.core.memory.LocalHasher.PROVIDER
        }
        if (isRemote(context)) return providerOf(context)
        return com.mcp.core.memory.LocalHasher.PROVIDER
    }

    /**
     * 从 baseUrl 推导 /embeddings 端点。
     *
     * 三种都要认（与 OpenAIClient 里 chat 端点的推导口径一致）：
     *  - 已经带 /embeddings → 原样返回；
     *  - 带 /v1 或 /v1/ → 补 /embeddings；
     *  - 只有 host:port → 补 http:// 与 /v1/embeddings（Ollama 之类的本地网关）。
     */
    fun embeddingsEndpoint(rawBase: String): String? {
        var base = rawBase.trim()
        if (base.isEmpty()) return null
        if (base.endsWith("/embeddings")) return base
        base = base.trimEnd('/')
        if (!base.startsWith("http://") && !base.startsWith("https://")) base = "http://" + base
        if (base.endsWith("/v1")) return base + "/embeddings"
        if (base.contains("/v1/")) return base + "/embeddings"
        return base + "/v1/embeddings"
    }
}