package com.mcp.deepseek

/**
 * 一个 OpenAI 兼容配置档案（设置页中以「文件夹」形式呈现，按模型名命名）。
 *
 * 包含：url / key / 模型名 / 温度 / 最大输入(tokens) / 最大输出(tokens) /
 * 上下文窗口(tokens) / 跳过证书校验 / 思考强度(reasoning_effort) / 是否走 Responses API。
 * 语音（转写/TTS）为全局独立设置，不并入档案。
 */
data class OpenAIProfileConfig(
    val id: String,
    val model: String,
    val baseUrl: String,
    val apiKey: String,
    val temperature: Double,
    val maxOutput: Int,
    val contextWindow: Int,
    val maxInput: Int,
    val insecureSkipVerify: Boolean,
    val reasoningEffort: String,
    val groupName: String = "",
    /**
     * 是否改用 OpenAI **Responses API**（`/v1/responses`）而不是 Chat Completions。
     *
     * 为什么是**档案级**而不是全局开关：支持与否取决于具体网关（同一台机器上可能一份档案走
     * 官方 OpenAI、另一份走只实现了 /chat/completions 的第三方兼容层）。做成全局开关，
     * 用户在两个网关之间切换时就必然有一边打不通；档案级则跟着 baseUrl 自动走。
     * 默认 false：Chat Completions 是兼容性最广的基线，不能让升级把存量档案打挂。
     */
    val useResponsesApi: Boolean = false,
    /**
     * 是否允许本档案向 `{baseUrl}/files` 上传文档（Files API）。
     *
     * 为什么是档案级且**默认关**：`/files` 是独立于对话协议之外的服务端点，只有官方 OpenAI
     * 与部分兼容网关实现了它（Ollama / vLLM 之类通常没有）。开关关闭时图片链路完全不受影响
     * （Chat 走 `image_url`、Responses 走 `input_image.image_url`，都是规范保证的路），
     * 只有文档不可用——这个边界由用户在档案里显式划定，而不是由"上传失败"临时决定。
     */
    val enableFilesUpload: Boolean = false,
)

/**
 * 一个「API 分组」：同一 baseUrl 下的一批档案（设置页里折叠成一组显示）。
 *
 * 分组没有独立持久化实体 —— [key] 是规范化后的 baseUrl，[profiles] 是实时归并结果。
 * 这样档案的增删改不需要同步维护分组表，也就不会出现「分组里挂着已删档案」的脏数据。
 */
data class OpenAIProfileGroup(
    val key: String,
    val name: String,
    val baseUrl: String,
    val profiles: List<OpenAIProfileConfig>,
)
