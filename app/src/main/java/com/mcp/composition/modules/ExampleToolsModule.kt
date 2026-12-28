package com.mcp.composition.modules

import com.mcp.toolbox.ToolDef
import com.mcp.deepseek.AuthPrefs
import com.mcp.toolbox.examples.DeepSeekHit
import com.mcp.toolbox.examples.DeepSeekPage
import com.mcp.toolbox.examples.DeepSeekWebToolsApi
import com.mcp.toolbox.examples.FetchBackend
import com.mcp.toolbox.examples.SearchBackend
import com.mcp.toolbox.examples.deepSeekFetchBackend
import com.mcp.toolbox.examples.deepSeekSearchBackend
import com.mcp.toolbox.examples.calculator
import com.mcp.toolbox.examples.currentTime
import com.mcp.toolbox.examples.httpRequest
import com.mcp.toolbox.examples.stringLength
import com.mcp.toolbox.examples.webFetch
import com.mcp.toolbox.examples.webSearch
import com.mcp.toolbox.examples.webTools

internal object ExampleToolsModule : ToolModule {
    override val name: String = "example"

        override fun contribute(ctx: ToolModuleContext): List<ToolDef> = buildList {
        val context = ctx.context
        val auth = ctx.auth
        val orchestrator = ctx.orchestrator
        val skillManager = ctx.skillManager
        val toolboxProvider = ctx.toolboxProvider
        val mcpRegistryProvider = ctx.mcpRegistryProvider

        // 把一个把 :llm 客户端适配成 :tool-compiler 注入接口的实现装上（单一注入点，幂等）。
        webTools = DeepSeekWebToolsAdapter
        // 1. 示例 / 自测工具（calculator / currentTime / stringLength / httpRequest / webSearch）
        add(calculator())
        add(currentTime())
        add(stringLength())
        add(httpRequest())
        // 两个联网工具：都带一个「在线分支」后端。开关关时后端返回 null，工具走内置实现
        // （Bing/DDG、本地 HTML 抓取）；开但拿不到 Key 时后端返回一个只会抛明确错误的实现，
        // 由工具把错误渲染成 {"error":...}——不静默回落到内置，避免用户以为在用 DeepSeek。
        add(webSearch { deepSeekSearchBackendOrNull(auth) })
        add(webFetch { deepSeekFetchBackendOrNull(auth) })
        }
}

/**
 * 组合根：把设置里的「DeepSeek 联网开关 + Key 解析」接到工具侧的注入点上。
 *
 * 三种结局，刻意区分开：
 *  1. 开关关 → 返回 null，工具走内置分支（Bing/DDG、本地 HTML 抓取），不掉能力。
 *  2. 开关开且有 Key → 返回真实后端（DeepSeek Search / Fetch，按次计费）。
 *  3. 开关开但扫不到 Key → 返回一个「只会抛明确错误」的后端：**不静默回落**。
 *     静默回落会让用户以为在用 DeepSeek，其实走的是 Bing。
 *
 * Key 来源与 TTS 共用 AuthPrefs.resolveDeepSeekWebApiKey（单一事实源）：
 * 只认 OpenAI 兼容 API Key（sk-...），与 DeepSeek 逆向后端的登录态无关。
 */
private fun deepSeekSearchBackendOrNull(auth: AuthPrefs): SearchBackend? {
        if (!auth.isDeepSeekWebToolsEnabled()) return null
        val key = auth.resolveDeepSeekWebApiKey()
        return object : SearchBackend {
        override suspend fun search(query: String, num: Int): String {
            if (key.isNullOrBlank()) {
                throw IllegalStateException(
                    "已开启 DeepSeek 联网，但没找到可用的 DeepSeek API Key（sk-...）。" +
                        "请在模型配置里新建一份 baseUrl 为 https://api.deepseek.com 的档案并填 Key，" +
                        "或在设置里关掉「使用 DeepSeek 联网服务」改用内置搜索。"
                )
            }
            return deepSeekSearchBackend(apiKey = key, query = query, num = num)
        }
        }
}

/** 与 [deepSeekSearchBackendOrNull] 同构，只是换端点。 */
private fun deepSeekFetchBackendOrNull(auth: AuthPrefs): FetchBackend? {
        if (!auth.isDeepSeekWebToolsEnabled()) return null
        val key = auth.resolveDeepSeekWebApiKey()
        return object : FetchBackend {
        override suspend fun fetch(url: String): String {
            if (key.isNullOrBlank()) {
                throw IllegalStateException(
                    "已开启 DeepSeek 联网，但没找到可用的 DeepSeek API Key（sk-...）。" +
                        "请在模型配置里新建一份 baseUrl 为 https://api.deepseek.com 的档案并填 Key，" +
                        "或在设置里关掉「使用 DeepSeek 联网服务」改用内置抓取。"
                )
            }
            return deepSeekFetchBackend(apiKey = key, url = url)
        }
        }
}

/** 把 :llm 的 DeepSeek 客户端适配到 :tool-compiler 的注入接口。 */
private object DeepSeekWebToolsAdapter : DeepSeekWebToolsApi {
        override suspend fun search(apiKey: String, query: String, count: Int?): DeepSeekPage {
        val page = com.mcp.deepseek.DeepSeekWebTools.search(apiKey = apiKey, query = query, count = count)
        return DeepSeekPage(
            title = "",
            content = "",
            results = page.results.map {
                DeepSeekHit(
                    title = it.title,
                    url = it.url,
                    snippet = it.snippet,
                    summary = it.summary,
                    rerankScore = it.rerankScore,
                    siteName = it.siteName,
                    date = it.date,
                    authority = it.authority,
                )
            },
        )
        }

        override suspend fun fetch(apiKey: String, url: String): DeepSeekPage {
        val page = com.mcp.deepseek.DeepSeekWebTools.fetch(apiKey = apiKey, url = url)
        return DeepSeekPage(title = page.title, content = page.content, results = emptyList())
        }
}
