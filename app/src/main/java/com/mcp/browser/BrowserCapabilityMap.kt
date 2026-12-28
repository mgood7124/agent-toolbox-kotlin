package com.mcp.browser
    
    import com.mcp.core.tool.ToolGroups
    
    /**
     * 浏览器工具的**能力面**声明——对齐 browser-use 1.0 的 helper 集合。
     *
     * 背景：本仓库曾同时存在两套浏览器自动化实现——
     *   1. 内嵌 WebView（[WebBrowser] + [com.mcp.BrowserTools]），用户看得见、延迟为零；
     *   2. PRoot 里的真 Chromium + 原生 CDP（browser-use CLI），CDP 能力全、但要靠镜像看画面。
     * 两套并存时模型会在「按 #编号点」和「按 AX/坐标点」之间反复试错，行为不可预测。
     *
     * 现在只保留 **WebView 主引擎**：你在内置浏览器里看到的就是 agent 操作的对象。
     * 代价写在这里，别假装没有：
     *  - 没有 `cdp(Domain.method)`：WebView 不开 adb 就没有 CDP 端点，任意协议调用不可得；
     *  - 合成事件 isTrusted=false：多数站点够用，强校验站点（部分银行/风控页）会拒绝。
     *
     * 本文件是「哪个 helper 对应哪个工具」的单一事实源（AGENTS.md §1.2）：
     * 工具注册（BrowserTools.kt）与文档（docs/browser-use-alignment.md）都以它为准，
     * 新增/改名时改这一处，别在两处各写一份。
     */
    object BrowserCapabilityMap {
    
        /**
         * 上游 helper → 本仓库工具。值为 null 表示**没有对等能力**（不是没做，是做不到）。
         *
         * 键是 browser_harness.helpers 里的函数名（browser-use 1.0.8 实测的 26 个核心 helper）。
         */
        val HELPER_TO_TOOL: Map<String, String?> = linkedMapOf(
            // ── 导航与标签 ────────────────────────────────────────────────
            "goto_url" to "browser_navigate",
            "new_tab" to "browser_tabs",          // action=new
            "list_tabs" to "browser_list_tabs",
            "current_tab" to "browser_state",     // 状态里带当前标签信息
            "switch_tab" to "browser_tabs",       // action=select
            "activate_tab" to "browser_tabs",     // action=select（WebView 无独立「前台」概念）
            "close_tab" to "browser_tabs",        // action=close
            "ensure_real_tab" to null,            // 无内部页/agent 标签的区分，不需要
    
            // ── 页面读取 ──────────────────────────────────────────────────
            "page_info" to "browser_state",
            "capture_screenshot" to "browser_screenshot",
            "js" to "browser_evaluate",
            "drain_events" to "browser_events",
    
            // ── 元素定位与交互 ────────────────────────────────────────────
            "click_at_xy" to "browser_click_at",
            "fill_input" to "browser_fill",
            "type_text" to "browser_type",        // 向当前焦点逐字输入
            "press_key" to "browser_press_key",
            "dispatch_key" to "browser_press_key", // 带 selector 的变体
            "scroll" to "browser_scroll",
            "upload_file" to "browser_file_upload",
            "iframe_target" to "browser_frame",
    
            // ── 等待 ──────────────────────────────────────────────────────
            "wait" to "browser_wait",             // mode=timeout
            "wait_for_load" to "browser_wait",    // mode=load
            "wait_for_element" to "browser_wait", // mode=selector / visible
            "wait_for_network_idle" to "browser_wait", // mode=idle
    
            // ── 网络 ──────────────────────────────────────────────────────
            "http_get" to "browser_http_get",
    
            // ── 无对等能力（WebView 做不到）────────────────────────────────
            "cdp" to "browser_cdp",               // root 后经 abstract socket 转发，真协议层
            "type_secret" to null,                // 上游的密钥脱敏通道；本仓库靠 ask_user 人工确认
            "secret_names" to null,
            "solve_captcha" to null,              // 上游走云端求解；本仓库不接
            "search" to "web_search",             // 走基础工具的联网搜索，不走浏览器
            "downloads" to "browser_download",
            "checkpoint" to null,                 // 录制打点；WebView 侧无录制
            "show_image" to "read_image",         // 多模态读图（基础工具）
            "report_issue" to null,
        )
    
        /** 没有对等能力的 helper 及原因（工具描述/文档里要给模型看到）。 */
        val MISSING_REASONS: Map<String, String> = mapOf(
            "cdp" to "需要设备 root：CdpBridge 把 WebView 的 abstract socket 转发到 127.0.0.1:9225，再用真 CDP 协议调用；无 root 时退回 browser_run_program",
            "type_secret" to "本仓库的密钥输入走 ask_user 由用户亲自确认，不做程序化脱敏注入",
            "secret_names" to "同上：没有可枚举的密钥通道",
            "solve_captcha" to "验证码由用户人工处理，不接云端求解",
            "checkpoint" to "WebView 侧没有录制能力",
            "report_issue" to "无上游遥测通道",
            "ensure_real_tab" to "WebView 池里没有内部页/agent 标签的区分，该 helper 无意义",
        )
    
        /** 分组：核心（默认开）与高级（默认关），与 [ToolGroups] 保持同一口径。 */
        fun isCore(tool: String): Boolean = ToolGroups.groupIdOf(tool) == "browser"
    }
    