package com.mcp.ptc

import kotlinx.coroutines.asCoroutineDispatcher
import android.util.Log
import com.mcp.RootConfirmGate
import com.mcp.toolbox.ToolCallException
import com.mcp.toolbox.Toolbox
import com.mcp.toolbox.ptc.PtcDispatchEvent
import com.mcp.toolbox.ptc.PtcEventKind
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.Function
import org.mozilla.javascript.EvaluatorException
import org.mozilla.javascript.JavaScriptException
import org.mozilla.javascript.RhinoException
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import java.util.concurrent.atomic.AtomicInteger

/** JS dispatch 单次调用的最大时长（与外层 ChatBridge 120s 超时对齐；30s 缓冲）。 */
private const val JS_DISPATCH_TIMEOUT_MS = 280_000L
private const val TAG_JS = "JsEngine"

/** 指令观察者检查间隔（条）：约每 1 万条指令检查一次取消标志，开销可忽略。 */
private const val INSTRUCTION_CHECK_INTERVAL = 10_000

/**
 * JS 执行线程池大小 = 可同时运行的 run_code 数量（跨会话共享的**并发上限**）。
 *
 * 取 4 是折中：更大的并发并不能缩短总时长（每次 run_bash 子调用都要 fork PRoot
 * 解释器进程，内存与 CPU 会互相抢占），与 AgentOrchestrator 里 PoW 并发上限 3 同类考量。
 */
private const val JS_POOL_SIZE = 4

/** 线程命名计数器：ptc-js-0 / ptc-js-1 …，便于日志排查与并发问题定位。 */
private val JS_THREAD_SEQ = AtomicInteger(0)

/**
 * P1-C：run_code 的 JS 执行引擎（in-JVM Rhino）。
 *
 * 与老 Python/Node 分支相比，完全去掉 PRoot + 跨进程 JSONL 轮询。
 * 执行链：`model → run_code → JsEngine.run → Rhino eval → bridge.dispatch → Toolbox.dispatch`
 *
 * JS 侧 API：`tools.<name>(arg)`（单 object 参数），返回字符串结果。
 *
 * @author auto (P1-C)
 */
object JsEngine {

    private const val TAG = TAG_JS
    // JS_DISPATCH_TIMEOUT_MS 已提到文件级常量，供 JsDispatchBridge 共用

    data class JsResult(
        val stdout: String,
        val ret: String?,
        val err: String?,
        val costMs: Long,
        /** 程序内子调用清单（工具名/成败/耗时），随 run_code 结果回前端渲染（上限见 MAX_CALLS_IN_RESULT）。 */
        val calls: List<PtcCallSummary> = emptyList(),
        /** 子调用总次数（不受清单上限影响，用于 tool_calls 统计）。 */
        val callCount: Int = 0,
    )

    /**
     * run_code 的 JS 执行线程池（**有界多线程**，取代此前的单线程执行器）。
     *
     * 为什么要改：此前是 `newSingleThreadExecutor`（全进程唯一一条 `ptc-js`），所有会话的
     * run_code 排同一条队。一个会话的程序最长可跑 3600s（timeout_seconds 上限），而子调用在
     * JsDispatchBridge 里是 `runBlocking` 同步执行的，`tools.ask_user` 等用户作答期间更是把这条
     * 线程整个占住——这段时间里**其它会话的 run_code 全部堵死**，表现为「多会话一开工具就卡」。
     * 会话状态层（SessionState / toolExecScope / PtcBridge 文件 IPC）本就按 sid 并发，
     * 瓶颈只在这一条线程。
     *
     * 为什么多线程是安全的：`run` 内部每次新建自己的 Rhino ContextFactory（见下方实现），
     * Context 是线程亲和的，不同 run_code 之间不共享任何 JS 作用域 / 变量 / 计数器；
     * 子调用所需的 toolbox / allows / sid 都按调用传参，不落在任何全局状态上。
     *
     * 池大小见 [JS_POOL_SIZE]：既要让多会话能并发，又不至于让每次 run_bash 子调用 fork 出的
     * PRoot 解释器进程把内存打满。等待队列无界，但 run_code 的 withTimeout 包住了整个
     * withContext，排队时间计入 timeout_seconds——与改动前的行为一致。
     */
    val dispatcher: kotlinx.coroutines.CoroutineDispatcher =
        java.util.concurrent.Executors.newFixedThreadPool(JS_POOL_SIZE) { r ->
            Thread(r, "ptc-js-${JS_THREAD_SEQ.getAndIncrement()}").apply { isDaemon = true }
        }.asCoroutineDispatcher()

    fun run(
        jsCode: String,
        toolbox: Toolbox,
        allows: (String) -> String?,
        maxCalls: Int,
        timeoutSeconds: Long,
        parentId: String,
        description: String,
        depth: Int,
        /** 本次 run_code 的会话 id：程序内 ask_user 弹窗要投递到该会话的页面。 */
        sessionId: String? = null,
        /** 主线程判定（可注入以便单测）：主线程执行 JS 会阻塞 UI 并可能死锁，直接拒绝。 */
        // 注意：必须要求 myLooper() 非空——本地 JVM 单测里 Looper 是 Android 桩，两者都为 null，
        // 若只比较相等会被误判成主线程而拒绝执行。
        isMainThread: () -> Boolean = {
            val looper = android.os.Looper.myLooper()
            looper != null && looper == android.os.Looper.getMainLooper()
        },
    ): JsResult {
        if (isMainThread()) {
            return JsResult(
                stdout = "",
                ret = null,
                err = "run_code 不能在主线程执行：会阻塞 UI 并可能与工具回调死锁；请从 IO 线程调用",
                costMs = 0,
            )
        }
        Log.d(TAG, "[JS enter] parent=$parentId codeLen=${jsCode.length} maxCalls=$maxCalls")
        val started = System.nanoTime()

        // 工具名 JSON 由 Toolbox 缓存（B7：热路径不再每次重建/转义）
        val toolNamesJson = try { toolbox.namesJson() } catch (_: Throwable) { "[]" }

        val bridge = JsDispatchBridge(toolbox, allows, maxCalls, parentId, description, depth, sessionId)

        // 用户代码前面垫了多少行脚手架——报错行号必须减掉它才能还原成「程序第 N 行」
        var preludeLineCount = 0
        val source = buildString {
            appendLine("var _LOG = [];")
            appendLine("var __err = '';")
            appendLine("var __ret = undefined;")
            appendLine("var __LOG_FINAL = '';")
            appendLine("var __RET_STR = '';")
            appendLine("var __ERR_STR = '';")
            appendLine("")
            appendLine("function _log() {")
            appendLine("  for (var i = 0; i < arguments.length; i++) {")
            appendLine("    var v = arguments[i];")
            appendLine("    if (typeof v === 'string') _LOG.push(v);")
            appendLine("    else if (v === null || v === undefined) _LOG.push('');")
            appendLine("    else { try { _LOG.push(JSON.stringify(v)); } catch(e) { _LOG.push(String(v)); } }")
            appendLine("  }")
            appendLine("}")
            appendLine("function log() { _log.apply(this, arguments); }")
            appendLine("var print = log;")
            appendLine("var console = { log: log, info: log, warn: log, error: log, debug: log };")
            appendLine("")
            appendLine("function ToolCallError(toolName, message) {")
            appendLine("  var e = new Error(message);")
            appendLine("  e.name = 'ToolCallError';")
            appendLine("  e.toolName = toolName;")
            appendLine("  return e;")
            appendLine("}")
            appendLine("var _TOOL_NAMES = ${toolNamesJson};")
            appendLine("var tools = (function() {")
            appendLine("  var t = {};")
            appendLine("  for (var i = 0; i < _TOOL_NAMES.length; i++) {")
            appendLine("    var name = _TOOL_NAMES[i];")
            appendLine("    t[name] = (function(n) {")
            appendLine("      return function(a) {")
            appendLine("        var json;")
            appendLine("        if (arguments.length === 0) { json = '{}'; }")
            appendLine("        else if (typeof a === 'string') { json = a; }")
            appendLine("        else { try { json = JSON.stringify(a || {}); } catch(e) { json = '{}'; } }")
            appendLine("        var r = _dispatch(n, json);")
            appendLine("        if (typeof r === 'string' && r.indexOf('__PTC_ERR__') === 0) {")
            appendLine("          var o; try { o = JSON.parse(r.substring(11)); } catch (e2) { o = { toolName: n, message: String(r) }; }")
            appendLine("          throw ToolCallError(o.toolName || n, o.message || 'tool call failed');")
            appendLine("        }")
            appendLine("        return r;")
            appendLine("      };")
            appendLine("    })(name);")
            appendLine("  }")
            // tools.parallel：批量原语（对齐官方 Promise.all 的用途，换成同步形态）。
            //
            // 为什么不是 Promise.all：Rhino 不支持 await/Promise，而「不要写 await/Promise」
            // 是 SDK 段的硬约束——引入它等于自相矛盾。批量能力本身由宿主侧的
            // JDispatchBatch 实现（真正的并发发生在宿主线程，本循环只是收集参数）。
            //
            // 入参每项 { name, args }（args 可省）。出参 [{ ok, value } | { ok, error }]，
            // **逐条成败**、顺序与入参一致——**不抛**，批量要的就是这个粒度。
            //
            // ⚠️ **必须定义在 IIFE 内部**（挂到 t 上，即 return 之前）：
            // t 是这个 IIFE 的局部变量，闭合一经 `})();` 执行完，t 就不在作用域了。
            // 曾经把这段写在 `})();` 之后（`t.parallel = ...`），于是每次 run_code
            // 一进 eval 就抛 ReferenceError: t is not defined ——
            // 整个 PTC 通路瘫掉，连不带 tools 都没建出来。
            appendLine("  t.parallel = function(calls) {")
            appendLine("    if (!Array.isArray(calls)) throw new TypeError('tools.parallel 需要数组');")
            appendLine("    var payload = [];")
            appendLine("    for (var i = 0; i < calls.length; i++) {")
            appendLine("      var c = calls[i] || {};")
            appendLine("      var n = c.name || c.tool;")
            appendLine("      if (typeof n !== 'string' || !n) throw new TypeError('tools.parallel 第 ' + i + ' 项缺少 name');")
            appendLine("      var a = (c.args === undefined) ? {} : c.args;")
            appendLine("      var j;")
            appendLine("      if (typeof a === 'string') { j = a; }")
            appendLine("      else { try { j = JSON.stringify(a || {}); } catch (e3) { j = '{}'; } }")
            appendLine("      payload.push({ name: n, argsJson: j });")
            appendLine("    }")
            appendLine("    var r = _dispatchBatch(JSON.stringify(payload));")
            appendLine("    if (typeof r === 'string' && r.indexOf('__PTC_ERR__') === 0) {")
            appendLine("      var o2; try { o2 = JSON.parse(r.substring(11)); } catch (e4) { o2 = { message: String(r) }; }")
            appendLine("      throw ToolCallError('tools.parallel', o2.message || 'parallel failed');")
            appendLine("    }")
            appendLine("    return JSON.parse(r);")
            appendLine("  };")
            appendLine("  return t;")
            appendLine("})();")
            appendLine("")
            appendLine("")
            appendLine("try {")
            appendLine("  __ret = (function() {")
            preludeLineCount = lineSequence().count()
            // 用户代码先过一遍 const → let 归一化：Rhino 的块级 const 有静默取值 bug
            // （循环体里只有第一次迭代的值），且 for (const x of ...) 直接语法报错。
            // 等长替换，不影响行号/列号，来由见 PtcSourceNormalizer 的 KDoc。
            val normalizedJs = PtcSourceNormalizer.normalize(jsCode)
            for (ln in normalizedJs.split("\n")) appendLine("    $ln")
            appendLine("    return undefined;")
            appendLine("  })();")
            appendLine("} catch (e) {")
            appendLine("  __err = (e && e.name ? e.name : 'Error') + (e && e.toolName ? '[' + e.toolName + ']' : '') + ': ' + String(e && (e.message || e));")
            appendLine("}")
            appendLine("")
            appendLine("if (typeof __ret === 'undefined') { __RET_STR = ''; }")
            appendLine("else if (__ret === null) { __RET_STR = 'null'; }")
            appendLine("else if (typeof __ret === 'string') { __RET_STR = __ret; }")
            appendLine("else { try { __RET_STR = JSON.stringify(__ret); } catch(e) { __RET_STR = String(__ret); } }")
            appendLine("__ERR_STR = __err;")
            appendLine("__LOG_FINAL = JSON.stringify(_LOG);")
        }

    // ── 协作式取消（A2）─────────────────────────────────────────────
        // Rhino 同步执行不能从外部强杀；用解释执行 + 指令观察者，每 N 条指令检查取消标志，
        // 让「停止生成」能中断死循环/长任务（此前只能等 280s 超时）。
        val factory = object : ContextFactory() {
            override fun makeContext(): Context = super.makeContext().apply {
                optimizationLevel = -1              // 解释执行：只有此模式才会回调 observeInstructionCount
                languageVersion = Context.VERSION_ES6
                instructionObserverThreshold = INSTRUCTION_CHECK_INTERVAL
            }

            override fun observeInstructionCount(cx: Context, instructionCount: Int) {
                // 精确到「本次执行的发起会话」：无参 isRequested() 会遍历所有 sid 桶 ——
                // 任一历史会话点过停止就误杀当前 run_code。
                //
                // sid 取本次 run_code **显式透传**的 sessionId（而非进程级 PtcAudit.current()）：
                // 改成多线程池后多个会话的 run_code 真的并行，全局单值会被别的会话 bind 覆盖，
                // 「A 点停止结果杀掉 B」这类误伤会真实发生。拿不到 sid（子 Agent 等历史调用点）
                // 才退回 PtcAudit.current()，再退到仅看 globalFlag 的无参重载。
                val sid = sessionId ?: com.mcp.ptc.PtcAudit.current()
                val cancelled =
                    if (sid != null) PtcCancellation.isRequested(sid)
                    else PtcCancellation.isRequested()
                if (cancelled) throw PtcCancelledException()
            }
        }

        return try {
            factory.call { cx ->
                // deny-all：JS 不能访问任何 Java 类（Packages / java.*）。宿主能力只经 _dispatch 一个函数进入，
                // 而 _dispatch 是 Rhino BaseFunction（Scriptable），JS 侧看不到 getClass 等 Java 反射面。
                cx.setClassShutter { _: String -> false }
                val scope = cx.initStandardObjects()
                installJavaAccessTrap(scope)
                scope.put("_dispatch", scope, JDispatch { name, json -> bridge.dispatch(name, json) })
                // 批量派发：并发发生在宿主线程（见 JDispatchBatch），故这里直接复用同一条
                // dispatch 通路 —— 配额、会话绑定、事件、ask_user / run_root 闸门全都一致。
                // 另开一条通路等于并发侧与串行侧行为漂移，典型表现是「并发的调用不弹确认」。
                scope.put(
                    "_dispatchBatch",
                    scope,
                    JDispatchBatch { name, json -> bridge.dispatch(name, json) },
                )

                cx.evaluateString(scope, source, "runCode/$parentId", 1, null)

                val errStr: String = try { scope.get("__ERR_STR", scope).toString() } catch (_: Throwable) { "" }
                val retStr: String = try { scope.get("__RET_STR", scope).toString() } catch (_: Throwable) { "" }
                val logJson: String = try { scope.get("__LOG_FINAL", scope).toString() } catch (_: Throwable) { "[]" }

                // 用 kotlinx.serialization 解析日志数组：org.json 在本地 JVM 单测里是 Android 桩
                // （testOptions.unitTests.isReturnDefaultValues=true 会让 JSONArray 返回空），
                // 换掉后可被单测真实覆盖。
                val stdoutLines: List<String> = try {
                    val el = kotlinx.serialization.json.Json.parseToJsonElement(logJson)
                    val arr = el as? kotlinx.serialization.json.JsonArray
                    arr?.mapNotNull {
                        (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                    } ?: emptyList()
                } catch (_: Throwable) { emptyList() }

                val costMs = (System.nanoTime() - started) / 1_000_000
                val ret = if (retStr.isEmpty()) null else retStr
                val err = if (errStr.isEmpty()) null else errStr

                Log.d(TAG, "[JS exit] parent=$parentId [${costMs}ms] logN=${stdoutLines.size} ret=${ret?.length ?: 0}B err=${err?.length ?: 0}B calls=${bridge.callsCount}")
                JsResult(
                    stdout = stdoutLines.joinToString("\n"),
                    ret = ret,
                    err = err,
                    costMs = costMs,
                    calls = bridge.callSummaries,
                    callCount = bridge.callsCount,
                )
            }
        } catch (e: PtcCancelledException) {
            val costMs = (System.nanoTime() - started) / 1_000_000
            Log.i(TAG, "[JS cancel] parent=$parentId [${costMs}ms] calls=${bridge.callsCount}")
            JsResult(
                stdout = "", ret = null, err = e.message, costMs = costMs,
                calls = bridge.callSummaries, callCount = bridge.callsCount,
            )
        } catch (e: RhinoException) {
            // 解析期错误（语法不支持等）会逃到这里：脚手架里那层 JS try/catch 只能覆盖运行期，
            // 编译期根本进不去。此前它裸奔到调用方，被粗糙包成
            //   「JS execution failed: syntax error (runCode/…#53)」
            // 那个 #53 是**包装后**源码的行号（前置 51 行脚手架），模型看不出对应自己程序的第 2 行，
            // 于是完全无法自愈。这里归一化成用户坐标 + 出错行原文 + 已知缺口的改法。
            val costMs = (System.nanoTime() - started) / 1_000_000
            val msg = describeJsFailure(e, jsCode, preludeLineCount)
            Log.w(TAG, "[JS syntax] parent=$parentId [${costMs}ms] $msg")
            JsResult(
                stdout = "", ret = null, err = msg, costMs = costMs,
                calls = bridge.callSummaries, callCount = bridge.callsCount,
            )
        }
    }

    /**
     * 把 Rhino 的失败翻译成模型能直接照做的信息：**用户坐标**的行号、出错行原文、
     * 以及已知语法缺口对应的改法。
     */
    private fun describeJsFailure(e: RhinoException, userCode: String, preludeLines: Int): String {
        // +1：实测 Rhino 的 lineNumber() 比用户代码真实行号**恒小 1**（脚手架 k 行时，
        // 用户第 N 行报 k+N-1）。这个偏移由 JsEngineTest 的多行用例锁定，防止将来漂移。
        val userLine = e.lineNumber() - preludeLines + 1
        val lines = userCode.split("\n")
        val src = if (userLine in 1..lines.size) lines[userLine - 1].trim() else null
        // e.message 形如「syntax error (runCode/xxx#52)」：源名带着一大串 id 与描述，去掉
        val raw = (e.message ?: "JS 执行失败").substringBefore(" (runCode/").trim()

        val sb = StringBuilder(if (e is EvaluatorException) "语法错误" else "JS 执行失败")
        if (src != null) sb.append("（程序第 ").append(userLine).append(" 行）")
        sb.append("：").append(raw)
        if (!src.isNullOrEmpty()) sb.append('\n').append("出错行：").append(src)
        syntaxHint(src)?.let { sb.append('\n').append("改法：").append(it) }
        return sb.toString()
    }

    /**
     * Rhino（VERSION_ES6）**实测**的语法缺口 → 可直接照抄的改法。
     *
     * 最坑的是第一条：`for (const x of arr)` 解析失败，而 `for (let x of arr)` /
     * `for (var x of arr)` 完全正常——差别只在 const，而 const 恰恰是现代 JS 里最自然的写法。
     * 缺了这条提示，模型只会拿到一句「syntax error」，然后原样再写一遍。
     */
    private fun syntaxHint(line: String?): String? {
        if (line == null) return null
        return when {
            // await 是**解析期**就炸的保留字：报出来的是
            // 「identifier is a reserved word: await」，模型常以为是自己拼错了变量名，
            // 于是换个名字再写一遍 await —— 白撞。必须直接点名「本环境没有 await」。
            line.contains(Regex("\\bawait\\b")) ->
                "Rhino 不支持 await（没有微任务队列，await 是保留字，解析期就报错）。" +
                "本环境的 tools.* 调用是**同步**的：直接用返回值，不要 await —— 例如 " +
                "const r = tools.read_file({ path: \"...\" }); print(r);。" +
                "要并发就用 tools.parallel([{name, args}, ...])（一次最多 10 个），不要用 Promise。"
            line.contains(Regex("\\basync\\b")) ->
                "Rhino 不支持 async/await：函数写成普通 function，调用后直接用返回值（工具调用是同步的）。"
            line.contains(Regex("\\bPromise\\b")) ->
                "Rhino 不支持 Promise（本环境没有微任务队列）。要并发用 tools.parallel([{name, args}, ...])，" +
                "它一次最多 10 个、结果按入参顺序返回。"
            line.contains(Regex("for\\s*\\(\\s*const\\b")) ->
                "Rhino 不支持 for (const x of arr)。把 const 换成 let 或 var 即可（for (let x of arr) 实测可用），或改用 arr.forEach(function(x){ ... })。"
            line.contains("[...") ->
                "Rhino 不支持展开运算符 [...]。改用 concat / slice / apply，或手动循环构造数组。"
            line.contains(Regex("\\bclass\\s+\\w+")) ->
                "Rhino 不支持 class 声明。改用 function 构造器 + prototype。"
            line.contains(Regex("function\\s*\\w*\\s*\\([^)]*=")) ->
                "Rhino 不支持函数默认参数。改在函数体内判断 undefined 再赋默认值。"
            else -> null
        }
    }

    /**
     * Rhino 默认会把 Java 互操作入口挂到全局（Packages / java / javax / …）。
     * [Context.setClassShutter] 已把它们 deny-all 封死，**安全上没有问题**；
     * 问题在报错指向不了真因：
     *
     *   java.util.Base64 解析结果是 NativeJavaPackage（不是类对象），对它取方法再调用只会得到
     *     Cannot call property getEncoder in object [JavaPackage java.util.Base64].
     *     It is not a function, it is "object".
     *   读起来像「这个类没这个方法」，于是模型压根意识不到「本环境禁止 Java 互操作」这条边界，
     *   只会换个写法继续撞（实测连续两次都栽在这里）。
     *
     * 这里把这些全局换成「一碰就抛」的陷阱：第一次访问就给出写明边界与替代方案的错误，
     * 让模型能一次自愈。classShutter 保留不动——陷阱负责可读性，shutter 负责安全性（纵深防御）。
     */
    private val JAVA_GLOBAL_NAMES = listOf(
        "Packages", "java", "javax", "org", "com", "edu", "net", "javafx",
        "JavaAdapter", "JavaImporter", "importClass", "importPackage", "getClass"
    )

    private fun installJavaAccessTrap(scope: Scriptable) {
        for (name in JAVA_GLOBAL_NAMES) {
            // Rhino 把这些定义为 PERMANENT 属性，个别版本可能拒绝覆盖：失败就退回
            // classShutter 的原始行为（怪错但安全），不影响正确性。
            runCatching { scope.put(name, scope, JavaAccessTrap(name)) }
        }
    }

    /** 「禁止访问 Java 类」陷阱：任何属性访问 / 调用 / 构造都抛出可自愈的错误。 */
    private class JavaAccessTrap(private val root: String) : ScriptableObject(), Function {

        private fun deny(path: String): Nothing = throw JavaScriptException(
            "本环境禁止访问 Java 类（" + path + "）。JS 跑在禁用全部 Java 互操作的 Rhino 沙箱里：" +
                "java.* / Packages / importClass / Java.type 一律不可用，也没有 require / process / " +
                "fetch / Buffer / setTimeout。宿主能力只能通过 tools.工具名({ 参数: 值 }) 调用；" +
                "base64、JSON、时间戳等请用 tools.* 里的对应工具，或在程序内自己用 JS 实现。",
            "runCode", 0
        )

        override fun getClassName(): String = "JavaAccessTrap"
        override fun get(name: String, start: Scriptable): Any = deny(root + "." + name)
        override fun get(index: Int, start: Scriptable): Any = deny(root + "[" + index + "]")
        override fun has(name: String, start: Scriptable): Boolean = true
        override fun has(index: Int, start: Scriptable): Boolean = true
        override fun call(
            cx: Context, scope: Scriptable, thisObj: Scriptable, args: Array<Any>
        ): Any = deny(root + "(...)")
        override fun construct(cx: Context, scope: Scriptable, args: Array<Any>): Scriptable =
            deny("new " + root + "(...)")
    }
}


/**
 * PTC JS bridge：由 JS 调用宿主函数 `_dispatch(name, json)`（JDispatch，无 Java 反射面）。
 * 每个 dispatch 同步运行 suspend `Toolbox.dispatchOrThrow`（`runBlocking` + `withTimeout`）；
 * 失败抛 ToolCallException → JDispatch 返回哨兵串 → JS 侧还原成 ToolCallError（name/toolName/message）。
 */
class JsDispatchBridge(
    private val toolbox: Toolbox,
    private val allows: (String) -> String?,
    private val maxCalls: Int,
    private val parentId: String,
    private val description: String,
    private val depth: Int,
    /** 会话 id：ask_user 弹窗按它投递到发起方页面（多会话并行时不能靠全局推断）。 */
    private val sessionId: String?,
) {
    private val seq = AtomicInteger(1)
    // ⚠️ 必须原子：tools.parallel 会让多个宿主线程**同时**进来计数与判上限，
    // 非原子的读-判-写会双双越过 maxCalls（配额是防失控的唯一闸门，越过等于没有）。
    private val calls = AtomicInteger(0)
    val callsCount: Int get() = calls.get()

    /**
     * 程序内子调用清单（工具名 / 成败 / 耗时），随 JsResult 回到 run_code 结果 JSON，
     * 供前端在 run_code 卡片里渲染「调用了哪些工具、每个成没成」。
     * 上限 [MAX_CALLS_IN_RESULT]：超出只计数不再逐条展开，避免结果体积失控。
     */
    private val callSummaryList = java.util.Collections.synchronizedList(ArrayList<PtcCallSummary>())
    val callSummaries: List<PtcCallSummary> get() = synchronized(callSummaryList) { ArrayList(callSummaryList) }

    private fun recordCallSummary(name: String, ok: Boolean, ms: Long, error: String?) {
        if (callSummaryList.size >= MAX_CALLS_IN_RESULT) return
        callSummaryList.add(PtcCallSummary(name = name, ok = ok, ms = ms, error = error))
    }

    fun dispatch(toolName: String, argsJsonStr: String): String {
        val idx = seq.getAndIncrement()
        val callId = parentId.take(8).ifEmpty { "js" } + ".js.$idx"
        val t0 = System.nanoTime()
        try { Log.d(TAG, "[$parentId] -> $callId $toolName args=${argsJsonStr.take(120)}") } catch (_: Throwable) {}
        PtcEventBus.emit(
            PtcDispatchEvent(
                kind = PtcEventKind.PTC_CALL.type,
                callId = callId,
                name = toolName,
                sessionId = sessionId,
                parentId = parentId,
                depth = depth,
                description = description,
                arguments = argsJsonStr,
            )
        )
        return try {
            // 递增后再判：先判后增的话，并发下两个线程会同时通过检查。
            if (calls.incrementAndGet() > maxCalls) {
                calls.decrementAndGet()
                throw ToolCallException(toolName, "PTC 子调用次数达上限 $maxCalls")
            }
            allows(toolName)?.let { why -> throw ToolCallException(toolName, why) }
            val payload = if (argsJsonStr.isEmpty()) "{}" else argsJsonStr
            // 严格分发：schema 违规/未知工具/handler 抛错都变成 ToolCallException（JS 侧 ToolCallError）
            // 绑定「本次子调用所属会话」：工具本体按它取持久 shell / 预设等会话级状态。
            // Rhino 子调用全程同步跑在当前 ptc-js 线程上，用 SessionCtx（ThreadLocal）即可；
            // 不走协程元素是因为 runBlocking 会在同一线程上完成，跨线程迁移反而多余。
            var res = SessionCtx.with(sessionId) {
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeout(JS_DISPATCH_TIMEOUT_MS) { toolbox.dispatchOrThrow(toolName, payload) }
                }
            }
            // ask_user 子调用：dispatch 只产出 {"action":"ask_user",...} 字符串，不会弹窗。
            // 交给 PtcAskUserBridge 弹窗并挂起等待用户回答，把回答作为结果回给程序；
            // 未注册处理器时按普通结果透传（保持旧行为）。
            if (toolName == "ask_user" && res.trimStart().startsWith(ASK_USER_ACTION_PREFIX) && PtcAskUserBridge.available()) {
                val answer = SessionCtx.with(sessionId) {
                    kotlinx.coroutines.runBlocking { PtcAskUserBridge.awaitUserInput(sessionId, res) }
                }
                if (answer != null) res = answer
            }
            // run_root 子调用：未获授权时 dispatch 只产出 {"action":"root_confirm",...} 请求载荷。
            // 这里挂起等用户授权，批准则**真正执行命令**，把 stdout（或被拒文案）回给程序。
            //
            // 与 ask_user 分支的两点差别，都是必须的：
            //  1. **不判 available()**：无处理器时桥返回被拒文案而非透传载荷。
            //     透传会让模型以为命令已提交、实际一行没跑，那是静默谎报；
            //     ask_user 可以这么干是因为它的载荷本身就是一段合法提问结构，
            //     程序看到也能理解——root 载荷没有这种「至少可读」的性质。
            //  2. 结果无条件覆盖 res——桥永不返回 null，载荷没有任何机会漏给程序。
            //
            // 判据只用载荷前缀（[RootConfirmGate.isConfirmRequest]），不叠加工具名：
            // 前缀是闸门自己写出来的、唯一的事实源；再叠一层 `toolName == "run_root"`
            // 等于把判据复制到第二个文件，改一处忘一处就成静默绕过。
            if (RootConfirmGate.isConfirmRequest(res)) {
                res = SessionCtx.with(sessionId) {
                    kotlinx.coroutines.runBlocking {
                        PtcRootConfirmBridge.awaitAuthorization(sessionId, res)
                    }
                }
            }
            val cost = (System.nanoTime() - t0) / 1_000_000
            recordCallSummary(toolName, ok = true, ms = cost, error = null)
            try { Log.d(TAG, "[$parentId] <- $callId $toolName [${cost}ms] res=${res.take(120)}") } catch (_: Throwable) {}
            PtcEventBus.emit(
                PtcDispatchEvent(
                    kind = PtcEventKind.PTC_RESULT.type,
                    callId = callId,
                    name = toolName,
                    parentId = parentId,
                    depth = depth,
                    description = description,
                    arguments = argsJsonStr,
                    sessionId = sessionId,
                    result = res,
                )
            )
            res
        } catch (e: Throwable) {
            val cost = (System.nanoTime() - t0) / 1_000_000
            val errMsg = "PTC JS dispatchError [${cost}ms]: ${e.javaClass.simpleName}: ${e.message ?: e}"
            recordCallSummary(toolName, ok = false, ms = cost, error = e.message ?: e.javaClass.simpleName)
            try { Log.w(TAG, "[$parentId] !! $callId $toolName $errMsg") } catch (_: Throwable) {}
            PtcEventBus.emit(
                PtcDispatchEvent(
                    kind = PtcEventKind.PTC_RESULT.type,
                    callId = callId,
                    name = toolName,
                    parentId = parentId,
                    depth = depth,
                    description = description,
                    arguments = argsJsonStr,
                    sessionId = sessionId,
                    error = errMsg,
                )
            )
            throw when (e) {
                is ToolCallException -> e
                else -> ToolCallException(toolName, errMsg, e)
            }
        }
    }

    companion object {
        private const val TAG = "JsEngine"
    }
}
