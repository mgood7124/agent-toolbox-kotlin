package com.mcp.ptc

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 两个前端资源（chat.html = WebView，chat_desktop.html = 浏览器）共享链路的「防漂移」测试（B10）。
 *
 * 这两份文件历史上已因手工同步漂移过三次（token 进度条、clear 分支、send 附件策略），
 * 这里把「同源函数体必须逐字节一致」固化成单测，改一侧忘另一侧会立刻红。
 */
class HtmlAssetParityTest {

    /** 必须两侧一致的函数（编辑重发 / 重新生成 / 消息树 / 菜单 / 清理）。 */
    private val shared = listOf(
        "doRegenerate", "doEditResend", "showEditBar", "cancelEdit",
        "assignMessageIds", "assignUserMessageId", "addRowMenu", "showCtxMenu", "doFork",
        "purgeDeadMessages", "setBar", "stripLineProtocolCalls",
        // 压缩开关状态：两端必须逐字节一致，否则手机端显示「自动压缩已关闭」而桌面端不显示，
        // 用户在两端会得到相反的结论。
        "applyCompactionState",
        // 围栏屏蔽（围栏内一律视为示例）的辅助函数：两侧必须逐字节一致，否则
        // 「后端不执行、前端却剥离」这类漂移会重新出现。
        "isFenceLine", "fenceRanges", "isFencedLine", "stripCallsInText",
        // 多端同步：别端发起的流在本端「中途加入」时建气泡的函数，两端必须一致，
        // 否则手机会话与桌面会话对同一条流的渲染方式会漂移。
        "attachForeignStreamBubble",
        // run_code 卡片：程序内子调用清单必须两端一致（含状态点与转义规则）
        "renderPtcCalls",
        "renderToolCallCard",
        // 后台回执 / 压缩摘要统一卡片：两端必须同一套拆分与 .tool-call 渲染，
        // 否则同一条回执在手机与桌面长成两种样子（用户原话：不和任务回报一样，有点丑）。
        "splitNoticeBody", "makeNoticeCard",
        // root 命令授权确认弹窗：两端必须逐字节一致。它是**安全闸门**——
        // 两端漂移的后果不是显示难看，而是一端能批准、另一端不能（或反过来）。
        "renderRootConfirm", "closeRootConfirm",
        // 本轮错误展示：这是用户唯一能知道「为什么停在半路」的通道。
        // 两端漂移的后果是「手机说清楚了、桌面不说」或反之，必须逐字节一致。
        // 现役函数名是 showErrorInCurrentBubble（showBubbleError 是旧名，两端都已不存在），
        // 背后的 .err-text 块也一并校验：只一致地「写进去」但一端没有样式同样算漂移。
        "showErrorInCurrentBubble", "clearBubbleError", "toolErrorBubbleText",
        // 运行时自述（子 Agent 自动续跑 / 后台任务回执）的识别与清洗：两端漂移的后果是
        // 一端把写给模型的驱动提示词画成用户气泡，另一端把它藏起来——同一个会话两个真相。
        "wakeKind", "cleanWakeMentions",
        // 目标条：状态渲染与动作分发必须两端一致。漂移的后果是「手机能暂停、桌面点不动」，
        // 或同一条目标在两个端显示成不同的 phase/activation。
        "goalT", "goalNote", "setGoalOpen", "applyGoalState", "refreshGoalBar",
        "runGoalAction", "saveGoalEditor", "goalActionToast", "plainGoalText",
        // 任务面板：进度摘要、空态判定与条目渲染必须两端一致。漂移的后果是
        // 同一份待办在手机显示「2 已完成」、桌面显示「0 已完成」，或一端空列表仍占一行。
        "todoT", "setTodoOpen", "todoProgressText", "applyTodoState", "refreshTodoBar",
        // 发送/停止按钮的状态函数：两端漂移的后果是「手机打了字显示停止、桌面显示发送」，
        // 或一端切了 data-mode 另一端还在写 textContent（文字把图标冲掉）。
        "setSendMode"
    )

    private fun asset(name: String): String {
        val candidates = listOf(File("src/main/assets/$name"), File("../app/src/main/assets/$name"))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到资源 " + name + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private fun functionBody(src: String, name: String): String? {
        val m = Regex("function\\s+" + Regex.escape(name) + "\\s*\\(").find(src) ?: return null
        val open = src.indexOf('{', m.range.last)
        if (open < 0) return null
        var depth = 0
        var i = open
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) { i++; break } }
            }
            i++
        }
        return src.substring(m.range.first, i)
    }

    @Test
    fun `两个 HTML 的共享函数体保持一致`() {
        val webview = asset("chat.html")
        val desktop = asset("chat_desktop.html")
        val diffs = shared.mapNotNull { name ->
            val a = functionBody(webview, name)
            val b = functionBody(desktop, name)
            when {
                a == null && b == null -> "两边都找不到函数: " + name
                a == null -> name + " 只存在于 chat_desktop.html"
                b == null -> name + " 只存在于 chat.html"
                a != b -> name + " 实现已漂移（chat=" + a.length + "B, desktop=" + b.length + "B）"
                else -> null
            }
        }
        assertTrue("前端共享链路出现漂移:\n" + diffs.joinToString("\n"), diffs.isEmpty())
        // stripToolCalls 的函数体里含字符串花括号（'{"tool_calls' 等），brace 匹配不适用；
        // 改为校验「中文四行调用剥离」这一关键调用点在两侧都存在且一致。
        val stripCall = "result = stripLineProtocolCalls(result);"
        assertTrue("chat.html 缺少中文四行调用剥离", webview.contains(stripCall))
        assertTrue("chat_desktop.html 缺少中文四行调用剥离", desktop.contains(stripCall))
    }

    /**
     * 任务面板（todo dock）的两端契约。
     *
     * 面板是**只读投影**：数据由后端 todoState() 给，前端不猜状态、不自己算完成数。
     * 这里锁三件事：
     *  1. 结构 id 两端齐全（缺一个就会在运行时静默不渲染，测试里看不出来）；
     *  2. 文案字典的键两端齐全（新增语言只加字典，键少一个会退回 key 本身，
     *     用户会看到 "statusInProgress" 这种原始键名）；
     *  3. todos_changed 事件必须两端都接（否则工具写完清单，面板要等这一轮结束才更新）。
     */
    @Test
    fun `任务面板结构与本地化键两端齐全`() {
        val webview = asset("chat.html")
        val desktop = asset("chat_desktop.html")
        val ids = listOf("todoBar", "todoHead", "todoTitle", "todoProgress", "todoList")
        val textKeys = listOf(
            "title", "done", "active", "pending", "failed", "skipped",
            "statusCompleted", "statusInProgress", "statusPending", "statusFailed", "statusSkipped"
        )
        for ((name, src) in listOf("chat.html" to webview, "chat_desktop.html" to desktop)) {
            for (id in ids) {
                assertTrue("$name 缺少任务面板节点 #$id", src.contains("id=\"$id\""))
            }
            // 只取 TODO_TEXT 字典那一段，避免把页面里别处的同名标识误判成键。
            val start = src.indexOf("var TODO_TEXT = {")
            assertTrue("$name 缺少 TODO_TEXT 字典", start >= 0)
            val end = src.indexOf("var todoLang", start).let { if (it < 0) src.length else it }
            val dict = src.substring(start, end)
            for (key in textKeys) {
                assertTrue("$name 的 TODO_TEXT 缺少键 $key", dict.contains("$key:"))
            }
            assertTrue(
                "$name 未接 todos_changed 事件（清单写完面板不会即时刷新）",
                src.contains("event === \"todos_changed\"")
            )
            assertTrue(
                "$name 的任务面板不得自行解析 markdown / 猜状态（必须读 todoState 结构化快照）",
                src.contains("ChatBridge.todoState()")
            )
        }
    }

    /**
     * 目标条写入后的实时刷新契约。
     *
     * 此前目标条只在 onHistory / round_start / 终态事件里刷新；模型 `create_goal` 成功后若
     * 终态 done 投递失败（WebView 被标脏待重建），页面就一直不显示目标，直到冷重启重载历史。
     * 目标工具 / `/goal` 写完目标必须主动推 `goal_changed`，两端都要接。
     */
    @Test
    fun `目标条写入后必须实时推送刷新事件`() {
        val webview = asset("chat.html")
        val desktop = asset("chat_desktop.html")
        for ((name, src) in listOf("chat.html" to webview, "chat_desktop.html" to desktop)) {
            assertTrue(
                "$name 未接 goal_changed 事件（目标创建后目标条不会即时出现）",
                src.contains("event === \"goal_changed\"")
            )
        }
        val root = listOf(File(".."), File(".")).firstOrNull {
            File(it, "app/src/main/java/com/mcp/GoalTools.kt").exists()
        } ?: error("找不到仓库根目录")
        val bridge = File(root, "app/src/main/java/com/mcp/ChatBridge.kt").readText()
        val goalTools = File(root, "app/src/main/java/com/mcp/GoalTools.kt").readText()
        val goalDriver = File(root, "app/src/main/java/com/mcp/GoalDriver.kt").readText()
        assertTrue("ChatBridge 缺少 notifyGoalChanged() 推送入口", bridge.contains("fun notifyGoalChanged()"))
        assertTrue("目标工具成功后未通知前端刷新目标条", goalTools.contains("ChatBridge.notifyGoalChanged()"))
        assertTrue("目标轮自动暂停/阻塞后未通知前端刷新目标条", goalDriver.contains("ChatBridge.notifyGoalChanged()"))
    }

    /**
     * 发送 / 停止按钮的图标契约。
     *
     * 按钮里现在叠着三个 SVG（上箭头 / 停止方块 / 只读锁），靠 data-mode 显隐。
     * 这里锁三件事：
     *  1. 图标 class 与初始 data-mode 两端齐全（少一个就是静默的空白圆圈，编译期看不出来）；
     *  2. 状态函数两端都有；
     *  3. **不许再出现 sendBtn.textContent** —— 那是图标化之前的写法。一旦回归，
     *     赋值会把 SVG 节点整段冲掉，按钮只剩一圈紫色（没有图标），且不会有任何报错。
     */
    @Test
    fun `发送按钮图标与状态契约两端齐全`() {
        for ((name, src) in listOf("chat.html" to asset("chat.html"), "chat_desktop.html" to asset("chat_desktop.html"))) {
            assertTrue(
                "$name 的发送按钮缺少初始 data-mode",
                src.contains("id=\"send\" type=\"button\" data-mode=\"send\"")
            )
            for (cls in listOf("send-ico", "ico-send", "ico-stop", "ico-lock")) {
                assertTrue("$name 缺少发送按钮图标 .$cls", src.contains("class=\"$cls\""))
            }
            assertTrue("$name 缺少 setSendMode 定义", src.contains("function setSendMode(mode)"))
            assertTrue(
                "$name 的 sendBtn 仍在写 textContent（会把按钮内的 SVG 图标冲掉）",
                !src.contains("sendBtn.textContent")
            )
        }
    }

    /**
     * 排队消息自动发出（inbox.next-turn）时的前端状态契约。
     *
     * 症状：排队消息出队后模型确实在生成，但气泡不出现、按钮一直写「发送」，
     * 冷重启（重建页面 + onHistory）才看到内容。根因是这几条链路都假设
     * 「本轮由本端 send() 发起」：
     *   1. 上一轮的 done 会把 busy/currentAi 复位，而原生端紧接着就推进下一轮；
     *   2. 下一轮的 message_id/content 到达时 currentAi 为空、前端也从没置过 busy；
     *   3. 无人者负责把按钮切成「停止」，用户看到的就是「发出去了却没在生成」。
     * 这里把两侧必须存在的三条补偿逻辑锁死，改一侧忘另一侧会立刻红。
     */
    @Test
    fun `排队续轮事件处理器保持状态自愈`() {
        for ((name, src) in listOf("chat.html" to asset("chat.html"), "chat_desktop.html" to asset("chat_desktop.html"))) {
            // ① 本轮是不是本端点的发送：done 收尾据此判断能否复位，不能无条件清
            assertTrue("$name 应定义 lastRoundSelfSent", src.contains("let lastRoundSelfSent = false;"))
            // ② 流生命周期标记：本端已收工就别再接迟到的正文（否则凭空建孤儿气泡）
            assertTrue("$name 应定义 streamActive", src.contains("let streamActive = false;"))
            assertTrue("$name 应定义 streamFinished", src.contains("let streamFinished = false;"))
            assertTrue(
                "$name 的迟到事件闸门缺失（收工后仍会吃正文）",
                Regex("if \\(streamFinished && !streamActive").containsMatchIn(src)
            )
            // ③ user_bubble（排队补提问气泡）必须顺手接管 busy 与按钮文案
            // onChatEvent 是 `window.onChatEvent = function (...)` 形式，functionBody 取的是整页
            // 事件分发体（够用：下面几条断言都在它内部）。
            val bubble = functionBody(src, "onChatEvent") ?: src
            assertTrue(
                "$name 的 user_bubble 未接管流状态（排队消息会显示成「发送中却没在生成」）",
                bubble.contains("if (event === \"user_bubble\")") && bubble.contains("streamActive = true;")
            )
            // 旧契约曾要求 `lastRoundSelfSent || !busy`：留着 !busy 反而会把「done 迟到、
            // 下一轮已被原生端推起」误判成本轮结束（按钮打回发送、正文没处落）。
            // 现在本轮是否结束只看本端的轮次标记。
            assertTrue(
                "$name 的终态复位未保护下一轮（排队续轮会被打回「发送」）",
                // 现行判据：roundEndedHere = lastRoundSelfSent || wasStreamingAtTerminal
                // （streamActive 在上面已被置 false，用快照 wasStreamingAtTerminal 代替现值 ——
                //  见 chat.html 该行注释）。旧的 streamActive 版本断言已过时。
                (bubble.contains("roundEndedHere = lastRoundSelfSent || wasStreamingAtTerminal;") &&
                    !bubble.contains("lastRoundSelfSent || !busy"))
            )
        }
    }

    /**
     * 页面内「被调用但没定义」的纯前端工具函数必须为 0。
     *
     * 事故复盘：`chat.html` 里 `renderFlowUsage` 调用了 `fmtSize`，而 `fmtSize` 只存在于
     * `chat_desktop.html`（WebView 版漏拷）。运行时抛 `ReferenceError: fmtSize is not defined`，
     * 恰好打断在 `renderTokenLog()` **之前**，于是看板「一条流水都不显示、连表头都没有」，
     * 而原生侧日志完全正常（entries=10 rows=10）——排查了很久才发现是少了一个三行函数。
     *
     * 这条断言把「桌面端有、WebView 端被调用了却没有」的函数名钉死为零。
     */
    @Test
    fun `前端工具函数不得缺失`() {
        val fnRe = Regex("""function\s+([A-Za-z_$][\w$]*)\s*\(""")
        val assignRe = Regex("""(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*=\s*(?:function|\()""")
        for ((name, src) in listOf("chat.html" to asset("chat.html"), "chat_desktop.html" to asset("chat_desktop.html"))) {
            val defined = fnRe.findAll(src).map { it.groupValues[1] }.toMutableSet()
            defined += assignRe.findAll(src).map { it.groupValues[1] }
            // 只检查「已知曾缺失」的那几个公共工具函数，避免误伤对象方法/属性同名调用。
            for (fn in listOf("fmtSize", "fmtCompact", "fmtExact", "fmtHitPct", "getTimeStr", "renderFlowUsage")) {
                val called = Regex("""(?<![.\w$])""" + Regex.escape(fn) + """\s*\(""").containsMatchIn(src)
                if (called) {
                    assertTrue("$name 调用了 $fn() 但页面内没有定义（运行时会 ReferenceError）", fn in defined)
                }
            }
        }
    }

    /**
     * 前后端剥离算法一致性契约（B11）。
     *
     * 此前测试只锁「两个 HTML 互相同步」，但前端 JS 与后端 Kotlin 的剥离算法仍可能
     * 各自漂移（例如后端把整段 `.trim()` 换成只裁整行空白的 `trimBlankLines`，前端没跟）。
     * 一旦漂移，同一段文本在「执行路径（后端剥）」与「展示路径（前端剥）」会得到
     * 不同结果——用户看到的气泡与模型拿到的内容不一致。这里锁住两侧的关键标记。
     */
    @Test
    fun `前后端剥离算法使用同一套空白裁剪`() {
        val webview = asset("chat.html")
        val desktop = asset("chat_desktop.html")
        for ((name, src) in listOf("chat.html" to webview, "chat_desktop.html" to desktop)) {
            // 前端必须定义 trimBlankLines 辅助（与后端 com.mcp.toolbox.trimBlankLines 同语义）
            assertTrue("$name 应定义 trimBlankLines", src.contains("function trimBlankLines("))
            // XML 剥离与中文四行剥离都必须走 trimBlankLines，而不是整段 .trim()
            assertTrue(
                "$name 的 XML 剥离应走 trimBlankLines",
                Regex("return trimBlankLines\\(r\\)").containsMatchIn(src)
            )
            // 中文四行剥离：空白裁剪发生在 stripOneRound 内（每轮 return 时裁），
            // 而不是外层 out = trimBlankLines(...)。断言这条实际约束即可——
            // 原先锚定 `out = trimBlankLines(out.slice(` 是早期写法，实现重构后已不成立。
            assertTrue(
                "$name 的中文四行剥离应走 trimBlankLines",
                Regex("text: trimBlankLines\\(s\\.slice\\(0, cutStart\\)").containsMatchIn(src)
            )
        }
        // 后端同源函数：Kotlin 端必须存在 trimBlankLines（internal，供两套协议复用）
        val kotlinXml = run {
            val f = listOf(
                File("src/main/kotlin/com/mcp/toolbox/xmlProtocol.kt"),
                File("../tool-compiler/src/main/kotlin/com/mcp/toolbox/xmlProtocol.kt")
            ).firstOrNull { it.exists() }
            f?.readText() ?: error("找不到 xmlProtocol.kt")
        }
        assertTrue(
            "Kotlin 端应定义 trimBlankLines（internal）",
            kotlinXml.contains("internal fun trimBlankLines(")
        )
    }

    /**
     * ask_user 多问题提交的空答案判定契约（B12）。
     *
     * 曾把「拼接后的问题\n答案」拿去做空判定：多问题时每项都被加上 "[序号] 问题" 前缀，
     * 于是即使用户一个都没答，字符串仍恒非空 —— 走不到「取消」分支，反而把
     * "[1] 问题\n\n[2] 问题\n" 这种空壳当成用户回答喂给模型。
     * 修法：空判定必须基于 collectAnswer 的**原始**结果（不含问题标题）。
     * 这里锁住两侧 HTML 的 doAskSubmit 都按此实现，防止回退。
     */
    @Test
    fun `ask_user 多问题空判定基于原始答案`() {
        val webview = asset("chat.html")
        val desktop = asset("chat_desktop.html")
        for ((name, src) in listOf("chat.html" to webview, "chat_desktop.html" to desktop)) {
            val body = functionBody(src, "doAskSubmit")
                ?: error("$name 找不到 doAskSubmit")
            // 必须先把原始答案收集到 raw，再基于 raw 判空
            assertTrue(
                "$name 的 doAskSubmit 应先用 collectAnswer 收集 raw 原始答案",
                Regex("const raw = askQuestions\\.map\\(\\(q, qi\\) => collectAnswer\\(qi, q\\)\\)").containsMatchIn(body)
            )
            assertTrue(
                "$name 的空判定应基于 raw（原始答案）",
                body.contains("const anyFilled = raw.some(")
            )
            // 禁止回退：空判定不得再基于拼接后的 ans
            assertTrue(
                "$name 的空判定不得基于拼接后的 ans（问题标题会让它恒非空）",
                !body.contains("const anyFilled = ans.some(")
            )
        }
    }

    /**
     * Token 看板「清空流水」必须真删磁盘，两侧都不能只清前端数组。
     *
     * 曾出过的问题：chat_desktop.html 的 logClear 走了原生删除（ChatBridge.clearTokenFlow /
     * DELETE /web/api/token_flow），chat.html 却只有 `tokenLogList = []`。用户在手机上点清空，
     * 看板看着空了，切回会话时 restoreTokenFlow 又从磁盘把行灌回来，几百 MB 的小时分片也一直占盘。
     *
     * 共享函数体比对抓不到它：这行是顶层 addEventListener 匿名回调，不在任何具名函数体里，
     * 所以「两个 HTML 的共享函数体保持一致」全程绿。这里按标记串直接锁两侧。
     */
    @Test
    fun `清空流水必须删磁盘而非只清前端数组`() {
        val webview = asset("chat.html")
        val desktop = asset("chat_desktop.html")
        for ((name, src) in listOf("chat.html" to webview, "chat_desktop.html" to desktop)) {
            // 桌面端走 HTTP 桥（REMOTE_DESKTOP 分支），WebView 走 @JavascriptInterface，字面量不同。
            val hitsBackend =
                src.contains("ChatBridge.clearTokenFlow") || src.contains("/web/api/token_flow")
            assertTrue("$name 的 logClear 未触达后端删除链路", hitsBackend)
            // 禁止回退到「只清前端数组」的老写法。
            val legacyOnly = "logClear.addEventListener(\"click\", () => { tokenLogList = [];"
            assertTrue("$name 的 logClear 不得退化为只清前端数组", !src.contains(legacyOnly))
        }
    }
}
