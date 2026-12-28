package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * root 命令授权闸门的**契约测试**（源码级）。
 *
 * 为什么要源码级断言而不是跑一遍工具：授权链路横跨四处——
 * run_root handler、ChatBridge 拦截、前端弹窗、设置页开关——
 * 真跑起来需要设备已 root、要有真实 WebView、还要用户点弹窗。
 * 而这条链路上**任何一处漏掉闸门，后果都是静默的高危执行**，没有可观测的报错。
 * 于是用源码契约把「闸门必须在」钉死：谁改动时删掉了其中一环，这里立刻红。
 *
 * 覆盖的五条不变量：
 *  1. 默认可开关是关的（`getBoolean(KEY, false)`）——这是「新安全机制不能默认作废自己」；
 *  2. run_root 在未开启免确认时**只发确认请求、不执行**；
 *  3. 执行入口是 internal 且只有一个带 note 的包装（不被其它工具链直接调）；
 *  4. 拒绝文案明确禁止「换个工具绕过」；
 *  5. 弹窗与提交入口在双端前端都存在，且注解为空时不允许批准。
 */
class RootCommandAuthTest {

    private fun src(path: String, module: String = "app"): String {
        val candidates = listOf(
            File("src/$path"),
            File("../$module/src/$path"),
        )
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源文件 $path（尝试过: ${candidates.joinToString { it.path }}）")
        // 必须归一换行：本文件用 `"\n}\n"` 定位 handler 结束，而 Windows 工作区里
        // AndroidTools.kt 是 CRLF（`}\r\n`），不归一就永远 indexOf 不到，
        // 用例会在「未找到 run_root 定义」上长期假红 —— 而它守的是 root 授权闸门。
        return f.readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    private val androidTools = src("main/java/com/mcp/AndroidTools.kt")
    private val authPrefs = src("main/java/com/mcp/RootCommandAuth.kt")
    private val chatBridge = src("main/java/com/mcp/ChatBridge.kt")
    /** 确认载荷与「已授权执行」包装都在这个文件里（前端合约的一半）。 */
    private val contract = src("main/java/com/mcp/RootConfirmContract.kt")
    /** 授权流程本体（判请求 / 弹窗 / 等决定 / 执行 / 提交）都在这个闸门里。 */
    private val gate = src("main/java/com/mcp/RootConfirmGate.kt")
    private val webview = src("main/assets/chat.html")
    private val desktop = src("main/assets/chat_desktop.html")

    /**
     * 不变量 1：默认必须逐次确认。
     *
     * 缺省写成 true 的话，「允许所有」这个开关就等于默认开启——
     * 新加的安全机制在第一次启动时已经失效，而且用户完全不知情。
     */
    @Test
    fun `免确认开关默认关闭`() {
        assertTrue(
            "isAllowAllEnabled 的缺省值必须是 false",
            authPrefs.contains("getBoolean(KEY_ALLOW_ALL, false)"),
        )
        assertFalse(
            "不应存在缺省为 true 的免确认读取",
            authPrefs.contains("getBoolean(KEY_ALLOW_ALL, true)"),
        )
    }

    /** 不变量 2：未开启免确认时，run_root 只发确认请求，绝不自己执行。 */
    @Test
    fun `未授权时 run_root 只发确认请求`() {
        assertTrue(
            "run_root 必须先判 RootCommandAuth.isAllowAllEnabled",
            androidTools.contains("if (!RootCommandAuth.isAllowAllEnabled(context))"),
        )
        assertTrue(
            "未授权分支必须 return 确认请求",
            androidTools.contains("return@withContext rootConfirmRequest(command, reason, timeout)"),
        )
        // handler 内不得再有裸的 executeRootInternal 调用：那会绕过闸门直接执行。
        val handlerStart = androidTools.indexOf("fun runRoot(")
        val handlerEnd = androidTools.indexOf("\n}\n", handlerStart)
        assertTrue("未找到 run_root 定义", handlerStart >= 0 && handlerEnd > handlerStart)
        val handler = androidTools.substring(handlerStart, handlerEnd)
        assertFalse(
            "run_root handler 不得直接调 executeRootInternal（会绕过授权闸门）",
            handler.contains("executeRootInternal"),
        )
    }

    /**
     * 不变量 3：执行入口是 internal，且只有一个带 note 的包装。
     *
     * 关键在 handler 里那条 `executeRootApproved(...)`：它只在免确认开关打开时走，
     * 那条路径下 note 是「设置页已开启允许所有」——即用户此前已显式授权过一次。
     */
    @Test
    fun `执行入口受控`() {
        assertTrue(
            "executeRootApproved 应为 internal（只有 ChatBridge 能调）",
            contract.contains("internal fun executeRootApproved("),
        )
        assertTrue(
            "底层执行函数应为 internal 而非 private（包装要能调它）",
            androidTools.contains("internal fun executeRootInternal("),
        )
        assertFalse(
            "不应把 executeRootApproved 声明成 public",
            contract.contains("public fun executeRootApproved("),
        )
    }

    /** 不变量 4：拒绝文案必须堵住「换个工具绕过」这条路。 */
    @Test
    fun `拒绝文案禁止绕过且要求如实告知`() {
        assertTrue("应声明 denied 标记", contract.contains("\"denied\":true"))
        assertTrue(
            "应要求如实告知用户",
            authPrefs.contains("请如实告知用户"),
        )
        assertTrue(
            "应禁止改用其它工具绕过",
            authPrefs.contains("不要改用其它工具绕过"),
        )
        assertTrue(
            "应告知可在设置页开启免确认",
            authPrefs.contains("允许所有 root 命令"),
        )
    }

    /**
     * 不变量 5a：双端前端都要有确认弹窗，且共用同一套函数。
     *
     * 漏掉桌面端的后果是「手机端能授权、桌面端收不到事件」——用户在桌面点了没反应，
     * 而后端一直挂着等，最终按超时拒绝。看起来像随机故障。
     */
    @Test
    fun `双端前端都有 root 授权弹窗`() {
        for ((name, src) in listOf("chat.html" to webview, "chat_desktop.html" to desktop)) {
            assertTrue("$name 缺 root 确认弹窗 DOM", src.contains("id=\"rootConfirmModal\""))
            assertTrue("$name 缺命令展示区", src.contains("id=\"rcCmd\""))
            assertTrue("$name 缺执行理由展示区", src.contains("id=\"rcReason\""))
            assertFalse(
                "$name 不该再有执行注解输入框（注解改由模型给出，用户只判批不批）",
                src.contains("id=\"rcNote\""),
            )
            assertTrue("$name 缺允许按钮", src.contains("id=\"rcAllow\""))
            assertTrue("$name 缺拒绝按钮", src.contains("id=\"rcDeny\""))
            assertTrue("$name 未接入 root_confirm 流事件", src.contains("event === \"root_confirm\""))
            assertTrue(
                "$name 应调用后端 submitRootConfirm",
                src.contains("window.ChatBridge.submitRootConfirm(callId"),
            )
        }
    }

    /**
     * 用户只判「批不批」，不替模型写注解。
     *
     * 理由由模型作为 `reason` 参数给出、经载荷透传到弹窗（见下面「执行理由由模型给出」一条）。
     * 这里锁的是**反向**约束：前端不得再出现注解输入框、不得再有「必填才解禁」的逻辑——
     * 那套设计已被实测否掉（用户不知道该写什么，填出来的都是零信息量的话）。
     * 留着它等于把用户的负担又塞回来。
     */
    @Test
    fun `前端只让用户判批不批`() {
        for ((name, src) in listOf("chat.html" to webview, "chat_desktop.html" to desktop)) {
            assertFalse(name + " 不该再有注解输入框", src.contains("id=\"rcNote\""))
            assertFalse(name + " 不该再有「注解非空才解禁」的逻辑", src.contains("allow.disabled"))
            assertFalse(name + " 不该再有提交前判空的分支", src.contains("请先填写执行注解"))
            // 允许/拒绝是两个独立按钮，各自直接提交布尔值
            assertTrue(name + " 应有允许按钮直接提交 true", src.contains("closeRootConfirm(true)"))
            assertTrue(name + " 应有拒绝按钮直接提交 false", src.contains("closeRootConfirm(false)"))
            // 允许按钮**不得**带 disabled：注解输入框已取消，没有「解禁」这一步了。
            // 留着 disabled 会让按钮永久灰着、点了毫无反应——而视觉上只是"颜色淡一点"，
            // 很容易被当成"点了没生效"而不是"按钮压根没绑上"（实测踩过）。
            assertFalse(
                name + " 允许按钮不该带 disabled（已无注解必填，无需解禁）",
                Regex("id=\"rcAllow\"\\s+disabled").containsMatchIn(src),
            )
        }
        // 提交入口签名同步为布尔决策
        assertTrue(
            "submitRootConfirm 应接收布尔决策",
            chatBridge.contains("fun submitRootConfirm(callId: String, approved: Boolean)"),
        )
        assertTrue(
            "提交入口应委托闸门，不自己复述规则",
            chatBridge.contains("rootConfirmGate.submit(callId, approved)"),
        )
        // 提交入口必须**只做委托**。这里按函数体取证而非全文件搜名字：
        // 等待计数（awaitingRootConfirm）在 ChatBridge 里是**该有的**（判定函数要读它），
        // 全文件搜名字既会误报、也钉不住「入口自己动手改了状态」这个真问题。
        val submitAt = chatBridge.indexOf("fun submitRootConfirm(")
        assertTrue("未找到 submitRootConfirm", submitAt >= 0)
        val submitEnd = chatBridge.indexOf("\n    }", submitAt)
        assertTrue("submitRootConfirm 函数体未闭合", submitEnd > submitAt)
        val submitBody = chatBridge.substring(submitAt, submitEnd)
        assertTrue(
            "提交入口应委托闸门: " + submitBody,
            submitBody.contains("rootConfirmGate.submit(callId, approved)"),
        )
        assertFalse(
            "提交入口不得自行增删等待计数（那是闸门的职责）: " + submitBody,
            submitBody.contains("awaitingRootConfirm"),
        )
    }

    /**
     * 闸门必须真的执行命令，而不只是「批准后回一句成功」。
     *
     * 这是最容易在重构中丢掉的一环：把闸门抽出来后，很容易让它只负责等用户决定，
     * 执行另行处理——那就会变成「用户点了允许，模型收到成功，实际什么都没跑」，
     * 且没有任何报错。断言执行调用确实在闸门内，且 ChatBridge 不再自己执行。
     */
    @Test
    fun `批准后由闸门真正执行命令`() {
        assertTrue(
            "闸门应在批准后调 executeRootApproved",
            gate.contains("executeRootApproved(context, req.command, req.timeoutSec, req.reason)"),
        )
        assertFalse(
            "ChatBridge 不应再自己执行 root（那是闸门的职责）",
            chatBridge.contains("executeRootApproved"),
        )
        // 桥里仍会出现字符串 "root_confirm"——那是 emit 的**事件名**，必须有。
        // 要禁的是它自己**判前缀**（startsWith），那意味着判据被复制了一份。
        assertFalse(
            "ChatBridge 不该再自己判 root_confirm 前缀（判据已在闸门内聚）",
            chatBridge.contains("startsWith(" + "\"\"\"{\"action\":\"root_confirm\"}\"\""),
        )
    }

    /**
     * 停止 / 删会话必须撤掉待授权挂起。
     *
     * 漏掉的后果不是报错，而是「弹窗永远等下去」：会话列表一直黄着，
     * 用户点停止也没反应，且没有任何日志提示发生了什么。
     */
    @Test
    fun `会话删除与停止都撤掉待授权挂起`() {
        assertTrue(
            "forgetSession 应调闸门 cancelFor",
            chatBridge.contains("rootConfirmGate.cancelFor(sid)"),
        )
        val clearAt = chatBridge.indexOf("private fun clearPendingTools")
        assertTrue("未找到 clearPendingTools", clearAt >= 0)
        // 取到函数体结束（下一个同缩进的 "    }"），而不是固定字节数——
        // 固定窗口会随函数增长而漏检，正是这类断言最常见的失效方式。
        val clearEnd = chatBridge.indexOf("\n    }", clearAt)
        assertTrue("clearPendingTools 函数体未闭合", clearEnd > clearAt)
        val clearBody = chatBridge.substring(clearAt, clearEnd)
        assertTrue(
            "clearPendingTools（停止路径）应调闸门 cancelFor",
            clearBody.contains("rootConfirmGate.cancelFor(sid)"),
        )
    }

    /**
     * **PTC 程序内调用的两条路径都必须拦截授权请求。**
     *
     * 这是本 bug 的核心。`run_root` 未获授权时 handler 只产出一段 `root_confirm` 载荷，
     * 而 PTC 有三条互不相干的执行路径：
     *
     *  | 路径 | 入口 | 拦截点 |
     *  |---|---|---|
     *  |  模型直调 | executeToolAsync | ChatBridge 内的闸门调用 |
     *  |  程序内（Rhino） | JsEngine.dispatch | 本测试断言处 |
     *  |  程序内（PRoot guest） | PtcBridge.dispatchOne | 本测试断言处 |
     *
     * 漏掉任一条，那条路径上的载荷就会**原样变成工具结果**回传给程序或模型——
     * 表现为「模型收到一段莫名其妙的 JSON、界面毫无反应」。
     * 而 PTC 是**默认模式**（presets/ptc.json），只修直调路径等于闸门完全没生效。
     */
    @Test
    fun `PTC 程序内两条路径都拦截授权请求`() {
        for ((name, path) in listOf(
            "app/src/main/java/com/mcp/ptc/JsEngine.kt" to src("main/java/com/mcp/ptc/JsEngine.kt"),
            "app/src/main/java/com/mcp/ptc/PtcBridge.kt" to src("main/java/com/mcp/ptc/PtcBridge.kt"),
        )) {
            assertTrue(name + " 未接 root 授权拦截", path.contains("RootConfirmGate.isConfirmRequest"))
            assertTrue(name + " 未调授权桥", path.contains("PtcRootConfirmBridge.awaitAuthorization"))
            // 结果必须**无条件**覆盖原值：桥永不返回 null，载荷没有任何机会漏出去。
            // 若写成 `if (out != null) res = out`（照抄 ask_user 的形态），就退回了透传。
            //
            // 判据取「拦截块内不得出现 null 检查」而不是去比对赋值语句的具体形态：
            // 两条路径的写法本来就不同（JsEngine 覆盖 res、PtcBridge 直接 return），
            // 但**都不许有 null 判据**才是真正要守的不变量。
            val anchorAt = path.indexOf("RootConfirmGate.isConfirmRequest")
            assertTrue(name + " 未找到拦截分支", anchorAt >= 0)
            val block = path.substring(anchorAt, minOf(anchorAt + 900, path.length))
            assertTrue(name + " 拦截块内未调用授权桥", block.contains("awaitAuthorization"))
            assertFalse(
                name + " 拦截块内不得有 null 判据（照抄 ask_user 会让载荷透传）：" + block,
                block.contains("!= null"),
            )
        }
    }

    /**
     * 授权桥必须**永不返回 null**：无处理器时按拒绝处理，而不是把载荷透传给程序。
     *
     * 这是与 ask_user 的**关键差异**，必须显式钉住：ask_user 无处理器时返回 null 是安全的，
     * root 不行——载荷一旦透传，模型会以为命令已提交，实际一行都没跑。
     */
    @Test
    fun `授权桥无处理器时按拒绝而非透传`() {
        val bridge = src("main/java/com/mcp/ptc/PtcRootConfirmBridge.kt")
        assertTrue("桥应在无处理器时返回被拒文案", bridge.contains("return rootDeniedResult()"))
        // 返回类型必须是 String 而非 String?：类型上就不给「透传」留位置。
        assertTrue(
            "awaitAuthorization 返回类型应为 String（不可空），从类型上杜绝透传",
            bridge.contains("suspend fun awaitAuthorization(sessionId: String?, payloadJson: String): String {"),
        )
        // 控制流异常必须穿透，否则用户点停止后程序仍继续跑。
        assertTrue("CancellationException 必须穿透", bridge.contains("catch (e: CancellationException)"))
        assertTrue("PtcCancelledException 必须穿透", bridge.contains("catch (e: PtcCancelledException)"))
        assertTrue("ToolCallException 必须穿透", bridge.contains("catch (e: ToolCallException)"))
    }

    /**
     * 三个执行入口共用同一份闸门逻辑。
     *
     * 分开写则迟早出现「手机端要注解、桌面端不用」这类漂移；更糟的是
     * 「直调路径校验了命令、子调用路径没校验」这种**安全语义不一致**。
     */
    /**
     * 授权等待**没有超时**，且等待时长从弹窗发出那一刻起算。
     *
     * 这两条是产品决定，不能被后来的改动悄悄改回去：
     *  - **无超时**：root 命令代价高，3 分钟自动拒绝等于「用户还没想清楚就被系统否了」；
     *  - **从弹窗起算**：`UserInputClock` 在 emit 之前 beginWait，那段时间从工具超时预算里扣除，
     *    所以用户想多久都行、run_code 不会自己先到点超时——这正是「不需要超时」的前提。
     */
    @Test
    fun `授权等待无超时且计时从弹窗发出开始`() {
        assertFalse("闸门不应有授权超时", gate.contains("CONFIRM_TIMEOUT"))
        assertFalse("闸门不应计算 deadline", gate.contains("deadline"))
        assertFalse("闸门不应比较剩余时间", gate.contains("remain"))
        // 取消仍必须生效，否则「无超时」就变成了「停不下来」
        assertTrue(
            "无超时必须靠取消收敛：轮询要检查用户停止",
            gate.contains("PtcCancellation.isRequested(sid)"),
        )
        val beginAt = gate.indexOf("UserInputClock.beginWait()")
        val emitAt = gate.indexOf("emitConfirm(")
        assertTrue("未找到 beginWait", beginAt >= 0)
        assertTrue("未找到 emitConfirm", emitAt >= 0)
        assertTrue(
            "beginWait 应早于 emitConfirm：等待时长要覆盖「弹窗投递」这一段",
            beginAt < emitAt,
        )
        assertTrue(
            "beginWait / endWait 应成对（否则 UserInputClock 累计值永不归零）",
            gate.contains("UserInputClock.endWait()"),
        )
    }

    /**
     * 执行理由由**模型**给出，经载荷透传到弹窗。
     *
     * 早期设计是让用户在弹窗里手填注解，实测是纯负担——用户不知道该写什么，
     * 填出来的多半是「允许」这类零信息量的话；而模型本来就知道自己为什么要这条命令。
     * 让 reason 必填还有个副作用：逼模型在动手前先说清目的，用户才有判断依据。
     */
    @Test
    fun `执行理由由模型给出并透传到弹窗`() {
        assertTrue(
            "run_root 必须要求模型给 reason（否则用户无从判断该不该批）",
            androidTools.contains("string(\"reason\")"),
        )
        assertTrue(
            "reason 缺失应报错（requireStr 而不是静默默认值）",
            androidTools.contains("val reason = args.requireStr(\"reason\", \"run_root\")"),
        )
        assertTrue("确认请求应带上 reason", contract.contains("\"reason\":"))
        assertTrue("闸门应把 reason 发给前端", gate.contains("put(\"reason\", req.reason)"))
        assertTrue(
            "审计应记模型给的理由（用户只点了批准，决定依据是模型写的）",
            gate.contains("executeRootApproved(context, req.command, req.timeoutSec, req.reason)"),
        )
        for ((name, src) in listOf("chat.html" to webview, "chat_desktop.html" to desktop)) {
            assertTrue(name + " 应展示模型给的理由", src.contains("data.reason"))
        }
    }

    /**
     * root 授权等待必须点亮会话列表黄灯 + 抖动导航入口。
     *
     * 这条链路有四环，缺一环都表现为「完全没反馈」——弹窗在眼前还好说，
     * 但用户切到别的会话后，那条 root 命令就一直挂着没人知道：
     *
     *  1. 闸门增减 [SessionState.pendingRootConfirm] 计数；
     *  2. [ChatBridge.isAwaitingUserInput] / [hasAwaitingUserInputExcept] 读这个计数；
     *  3. Tabs 收到 [onAwaitUserInputChange] 通知后重绘列表与导航入口；
     *  4. 抖动判定**排除当前会话**（正在看的会话弹窗就在眼前，再提示是打扰）。
     *
     * 第 2 环是最容易漏的：判定函数原本只看 ask_user 的 `pendingUserInput`，
     * 于是 root 等待期间会话列表一直是紫色（=模型在生成），用户完全不知道球在自己手里。
     */
    @Test
    fun `root 等待计入黄灯与抖动判定`() {
        // 1) 闸门必须增减计数
        assertTrue("闸门进入等待时应自增计数", gate.contains("markAwaiting(sid, +1)"))
        assertTrue("闸门退出等待时应自减计数", gate.contains("markAwaiting(sid, -1)"))
        // 顺序：先改计数再通知，否则 Tabs 刷新时读到旧值（表现为「亮一下又灭」）
        val inc = gate.indexOf("markAwaiting(sid, +1)")
        val notify = gate.indexOf("onAwaitChange(sid)")
        assertTrue("未找到自增", inc >= 0)
        assertTrue("未找到通知", notify >= 0)
        assertTrue("应先自增再通知", inc < notify)

        // 2) 两个判定函数都要读这个计数
        assertTrue(
            "isAwaitingUserInput 应读 awaitingRootConfirm（否则列表不变黄）",
            chatBridge.contains("if (st.awaitingRootConfirm.get() > 0) return true"),
        )
        assertTrue(
            "hasAwaitingUserInputExcept 应读 awaitingRootConfirm（否则汉堡不抖）",
            chatBridge.contains("if (st.awaitingRootConfirm.get() > 0) return@any true"),
        )
        // 判定必须**排除当前会话**：正在看的会话弹窗就在眼前，再抖是打扰
        assertTrue(
            "抖动判定应排除当前会话",
            chatBridge.contains("if (sid == excludeSid) return@any false"),
        )
        // 3) 通知链路复用 ask_user 那条
        assertTrue(
            "root 等待应复用 onAwaitUserInputChange 通知",
            chatBridge.contains("onAwaitChange = { sid -> onAwaitUserInputChange?.invoke(sid) }"),
        )
    }

    /**
     * 会话列表的黄灯只在「有活跃流任务」时才画（`hasActiveTask`），
     * 而 root 授权发生在工具执行期间——那时流任务必须仍在登记中，
     * 否则计数对了、列表里却因为 `ivLoading` 不可见而看不到黄灯。
     */
    @Test
    fun `黄灯依赖的流任务在授权期间仍活跃`() {
        val tabs = src("main/java/com/mcp/Tabs.kt")
        assertTrue(
            "黄灯动画应读 isAwaitingUserInput",
            tabs.contains("holder.ivLoading.setAwaitingUserInput(ChatBridge.isAwaitingUserInput(s.id))"),
        )
        // 流任务的清理点在 handleDone 之后（工具结果回传后才 complete），
        // 所以工具执行期间它仍然活跃——这条契约锁住「别把 complete 提前」。
        val clearAt = tabs.indexOf("if (StreamTaskManager.hasActiveTask(s.id)) {")
        assertTrue("未找到流任务判定", clearAt >= 0)
    }

    @Test
    fun `三个入口共用同一份授权逻辑`() {
        assertTrue(
            "直调入口应复用 runAuthorization",
            gate.contains("val outcome = runAuthorization(sid, req)"),
        )
        assertTrue(
            "程序内入口应复用 runAuthorization",
            gate.contains("return runAuthorization(sid, req)"),
        )
        // 两个入口都必须有「无处弹窗 → 按拒绝」的分支。
        assertTrue("直调入口应处理 sid 为空", gate.contains("if (sid.isNullOrEmpty() || req.command.isBlank())"))
        // 等待必须是分片轮询：裸 await 会占死 Rhino 线程、让停止按钮失效。
        assertTrue(
            "等待用户决定应分片轮询（否则 Rhino 线程被占死、停止失效）",
            gate.contains("withTimeoutOrNull(POLL_INTERVAL_MS) { deferred.await() }"),
        )
        assertTrue(
            "轮询应检查用户停止",
            gate.contains("PtcCancellation.isRequested(sid)"),
        )
    }

    /** 设置页开关必须存在且默认跟随偏好，而不是硬编码状态。 */
    @Test
    fun `设置页提供免确认开关`() {
        val frag = src("main/java/com/mcp/SettingsFragment.kt")
        assertTrue("设置页未读取 RootCommandAuth 偏好", frag.contains("RootCommandAuth.isAllowAllEnabled("))
        assertTrue("设置页未写回 RootCommandAuth 偏好", frag.contains("RootCommandAuth.setAllowAllEnabled("))
        // 开关的布局在 settings_card_runtime.xml（settings_page_app.xml 只是 include 它），
        // 断言查错文件会让本用例恒红（自 de524cc8 起），失去「设置页确实提供免确认开关」的回归检测力。
        val layout = src("main/res/layout/settings_card_runtime.xml")
        assertTrue("布局缺 switchRootAllowAll", layout.contains("@+id/switchRootAllowAll"))
    }
}