package com.mcp.llm

/**
 * 输出被 token 上限截断时给用户的可读提示（Chat Completions 与 Responses 两条路径共用）。
 *
 * 为什么必须写进正文：上游在 finish_reason=length / response.incomplete(max_output_tokens)
 * 时只是停止生成，应用如果只把半截文本当正常结束保存，用户看到的就是「输出到一半突然没了」，
 * 且历史里没有任何线索。提示直接并入 content（与既有的工具参数截断提示同一风格），
 * 用户回看会话也能知道原因、知道去调大「最大输出」。
 */
internal fun annotateTruncatedContent(
    content: String,
    thinking: String,
    limitField: String,
): String {
    val notice = if (content.isEmpty() && thinking.isNotEmpty()) {
        "> ⚠️ 思考内容过长，已达到 $limitField 输出上限，正文未能生成。\n" +
            "> 可在模型档案里调大「最大输出」，或降低思考强度（reasoning_effort）后重试。"
    } else {
        "> ⚠️ 输出达到 $limitField 上限被截断，回答不完整。\n" +
            "> 可在模型档案里调大「最大输出」后重试。"
    }
    return if (content.isEmpty()) notice else content + "\n\n" + notice
}
