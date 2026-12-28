package com.mcp.toolbox

/**
 * XML 工具调用协议的解析与剥离（与 [parseToolCallLineProtocol] / [stripLineProtocolCalls] 对等）。
 *
 * 为什么需要第二套：协议风格可选 line / xml / json，解析层必须**几套都认**，
 * 提示词教模型用哪套由用户偏好或预设声明决定，不与某个预设绑定。
 * （历史上 `minimal` 预设曾默认 XML，现已改为 line；按预设 id 锁协议的做法已移除。）
 *
 * 协议形态（模型输出，标签名里的 `｜` 是全角竖线 U+FF5C，两侧各一）：
 * ```
 * <｜｜DSML｜｜ invoke name="read_file">
 * <｜｜DSML｜｜ parameter name="id" string="true">call_1</｜｜DSML｜｜ parameter>
 * <｜｜DSML｜｜ parameter name="path" string="true">/sdcard/x.txt</｜｜DSML｜｜ parameter>
 * </｜｜DSML｜｜ invoke>
 * ```
 *
 * 语义约定（刻意与中文四行协议对齐，降低两套并存的认知成本）：
 *  - 一个 `<... invoke name="X">` 段 = 一次工具调用；`name` 即工具名；
 *  - 段内每个 `<... parameter name="K" ...>值</... parameter>` = 一个参数；
 *  - `name="id"` 的参数视作 callId（与「轮次」同义），不进入 arguments；
 *  - 值的类型：`string="true"` 声明为字符串，按原样取；否则走 [inferScalarXml]
 *    （布尔/数字原样，其余按 JSON 字符串），与旧行式标量推断口径一致；
 *  - 多行值原样保留（XML 内不需要定界块——标签本身就是边界），
 *    仅做「行尾统一 LF」与「去掉标签外的首尾空行」；
 *  - 围栏（``` / ~~~）内一律视为示例：不解析、不剥离（与中文四行同规则）；
 *  - `//` 前缀行视为示例（与中文四行同规则）。
 *
 * 容错：模型常把闭合标签写坏（`<｜｜DSML｜｜ parameter>` 缺 `string` 属性、
 * 或闭合写成 `<｜｜DSML｜｜ parameter`）。解析器按「尽力而为」处理：
 * 属性缺失不影响取值，闭合标签宽容匹配（见 XML_PARAM_CLOSE_RE）。
 *
 * @return 按出现顺序的工具调用列表；无则返回空列表（由上层回退其他解析路径）。
 */

/**
 * XML 协议的标签名前缀/后缀（`<｜｜DSML｜｜` 与 `｜｜>`）。
 *
 * 注意全角竖线 U+FF5C（｜）而非 ASCII 竖线（|）——模型输出用的是前者，
 * 但为兼容手写/转码差异，正则里两种都接受。
 */
// 已废弃：语义拆成 BAR_STD（标准单竖线）与 BAR（容错），见下方说明。

/**
 * 标准格式（**双竖线**，以此为准）：
 *
 * ```text
 * <｜｜DSML｜｜ calls>
 * <｜｜DSML｜｜ invoke name="工具名称">
 * <｜｜DSML｜｜ parameter name="参数名" string="true|false">参数值</｜｜DSML｜｜ parameter>
 * </｜｜DSML｜｜ invoke>
 * </｜｜DSML｜｜ calls>
 * ```
 *
 * **严格模式**：只接受下面的标准格式，任何偏差都视为语法错误并上报，
 * 不再做竖线数量 / 尖括号 / 闭合标签的容错 —— 容错会让模型永远学不会正确写法。
 */
private const val BAR = "｜"

/**
 * 开标签前缀：`<` + 竖线 + `DSML` + 竖线。
 *
 * **剥离入口专用，保持宽松**：单竖线虽是非法格式，但仍要能被认出来并剥掉。
 * 若这里也严格，写坏的协议串会整段漏进客户端正文（比解析失败更糟）。
 */
private val XML_OPEN_PREFIX = Regex("<$BAR{1,2}\\s*DSML\\s*$BAR{1,2}")

/** `invoke` 起始标签：`<｜｜DSML｜｜ invoke name="工具名">`。 */
private val XML_INVOKE_RE = Regex(
    "<$BAR{2}\\s*DSML\\s*$BAR{2}\\s*invoke\\b([^>]*)>",
    RegexOption.IGNORE_CASE,
)

/** `invoke` 结束标签：`</｜｜DSML｜｜ invoke>`。 */
private val XML_INVOKE_CLOSE_RE = Regex(
    "</$BAR{2}\\s*DSML\\s*$BAR{2}\\s*invoke\\s*>",
    RegexOption.IGNORE_CASE,
)

/** `parameter` 起始标签：`<｜｜DSML｜｜ parameter name="K" string="true">`。 */
private val XML_PARAM_RE = Regex(
    "<$BAR{2}\\s*DSML\\s*$BAR{2}\\s*parameter\\b([^>]*)>",
    RegexOption.IGNORE_CASE,
)

/** `parameter` 结束标签：`</｜｜DSML｜｜ parameter>`。 */
private val XML_PARAM_CLOSE_RE = Regex(
    "</$BAR{2}\\s*DSML\\s*$BAR{2}\\s*parameter\\s*>",
    RegexOption.IGNORE_CASE,
)

/**
 * 任意 DSML 标签（用于剥离时定位整段）。
 *
 * 必须覆盖**全部**标签名，而不只是 invoke/parameter：DeepSeek 习惯把调用
 * 包一层 `<｜｜DSML｜｜ calls>` 信封，只剥 invoke 段会留下一对空信封标签
 * 泄漏到气泡里（用户可见的原始协议串）。`result` 同理——它是回传给模型的
 * 工具结果信封，出现在助手正文里同样属于协议噪声。
 */
private val XML_ANY_TAG_RE = Regex(
    // `<` `/` 均可缺（模型会写出 `｜DSML｜｜ parameter>` 这种残片）。
    "<?/?$BAR{1,2}\\s*DSML\\s*$BAR{1,2}\\s*(invoke|parameter|calls|result)\\b[^>]*>?",
    RegexOption.IGNORE_CASE,
)

/**
 * `calls` / `result` 信封：从开标签吃到对应闭合标签，**连同标签之间的内容一起**。
 *
 * 为什么不能只靠 [XML_ANY_TAG_RE] 清标签：信封里若没有合法 `invoke`（模型写坏了、
 * 或只输出了一段 `calls` 包裹的裸文本），只删标签会把标签之间的内容原样留下——
 * 那正是用户看到的「协议串泄漏到气泡」。信封本身没有展示价值，整段移除。
 *
 * 非贪婪 + DOT_MATCHES_ALL：多个信封各自独立匹配，不会把中间正文一并吃掉。
 */
/**
 * DSML 前缀后面**不是**合法标签名的形态（写坏的残片）。
 *
 * 真实现场：模型把闭合标签写成斜线在竖线之后、或漏掉标签名只留属性，
 * 主体调用仍能解析成功（invoke 开标签合法、参数成对），坏残片被静默丢弃 ——
 * 客户端拿到看似正常的响应，模型永远不知道尾部写坏了。
 *
 * 捕获组 1 = 竖线之后到 > 之前的全部内容（供判断与报错引用）。
 */
private val DSML_TAG_TAIL_RE = Regex(
    "<[/]?[|｜]{1,2}\\s*DSML\\s*[|｜]{1,2}\\s*([^>]*)>",
    RegexOption.IGNORE_CASE,
)

/** 合法标签名（小写）。 */
private val DSML_LEGAL_TAGS = listOf("calls", "invoke", "parameter", "result")
private val XML_ENVELOPE_RE = Regex(
    "<?$BAR{1,2}\\s*DSML\\s*$BAR{1,2}\\s*(?:calls|result)\\b[^>]*>.*?</?$BAR{1,2}\\s*DSML\\s*$BAR{1,2}\\s*(?:calls|result)\\s*>",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)

/** 从属性串里取 `name="值"`（单双引号都接受）。 */
private val ATTR_NAME_RE = Regex("""\bname\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)

/** 从属性串里取 `string="true|false"`。 */
private val ATTR_STRING_RE = Regex("""\bstring\s*=\s*["']?\s*(true|false)\s*["']?""", RegexOption.IGNORE_CASE)

/**
 * 解析 XML 协议的工具调用。
 *
 * 只解析**围栏外、非 `//` 前缀**的内容（与中文四行协议同规则：围栏内是示例）。
 */
fun parseToolCallXmlProtocol(
    text: String,
    /** 补救说明的收集器：补救过的调用必须让模型知道哪里写错了（可为 null）。 */
    repairNotes: MutableList<String>? = null,
): List<ToolCallEnvelope> {
    if (text.isEmpty()) return emptyList()
    // 格式化补救：先抹掉缺标签名的孤立闭合残片（</｜｜DSML｜｜>）。
    // 这类残片会截断 invoke 段体，把后续参数挤到段外，导致调用静默缺参 ——
    // 真实现场：description 被挤出去，客户端报 missing required property。
    // 补救无损（该残片本身无语义），且语法问题仍会被 checkXmlProtocolSyntax 报出。
    // 先做**纯字面归一**：把 `<｜｜DSML｜｜ calls>` 这类「竖线后多了空格」的写法
    // 拉回标准形态。只动竖线与空白，不动任何内容 —— 归一后仍走原有解析。
    // 注意顺序：先**只**补竖线后的空格（不动竖线个数），
    // 再交给原有的严格解析器 —— 单竖线 / ASCII 竖线仍按既有规则拒绝。
    val pre = collapseDsmlTagNewlines(normalizeDsmlTagSpacing(text))
    val (repaired, strayNotes) = repairStrayDsmlClosersWithNotes(pre)
    repairNotes?.addAll(strayNotes)
    val lines = repaired.lines()
    val fenced = fenceRanges(lines)
    // 围栏内不解析：把围栏内的行整体替换成空行（保留行号，便于下面按原文定位）
    val effective = buildString {
        lines.forEachIndexed { idx, line ->
            if (isFencedLine(idx, fenced) || line.trimStart().startsWith("//")) append('\n')
            else append(line).append('\n')
        }
    }

    val result = mutableListOf<ToolCallEnvelope>()
    var searchFrom = 0
    while (true) {
        val invoke = XML_INVOKE_RE.find(effective, searchFrom) ?: break
        val attrs = invoke.groupValues[1]
        val name = ATTR_NAME_RE.find(attrs)?.groupValues?.get(1)?.trim().orEmpty()
        // 段体：invoke 开标签之后，到 invoke 闭合标签（或文本末尾）之前
        val bodyStart = invoke.range.last + 1
        val close = XML_INVOKE_CLOSE_RE.find(effective, bodyStart)
        val bodyEnd = close?.range?.first ?: effective.length
        val body = effective.substring(bodyStart, bodyEnd)
        // 游标必须**严格前进**，否则 `continue` 会原地打转。
        // 这里是外层 while(true) 的推进点，写错就是死循环（编译期看不出来，运行期卡死）。
        searchFrom = maxOf(searchFrom + 1, if (close != null) close.range.last + 1 else effective.length)

        if (name.isEmpty()) continue   // 无工具名的 invoke 段忽略（多半是残片）

        val args = LinkedHashMap<String, String>()
        // 本段的补救说明（展开 arguments 包等），最终并入调用方的收集器
        val segmentRepairNotes = mutableListOf<String>()
        // 参数值尾部粘了多余 JSON 的补救说明（见下面的 trimLeakedJsonTail）。
        val leakedTailNotes = mutableListOf<String>()
        // 本段内声明了 string="true" 的参数名：强制按字符串输出（局部，线程安全）
        val stringFlags = HashSet<String>()
        var callId = ""
        val seen = HashSet<String>()
        var p = 0
        while (true) {
            val open = XML_PARAM_RE.find(body, p) ?: break
            val pAttrs = open.groupValues[1]
            val key = ATTR_NAME_RE.find(pAttrs)?.groupValues?.get(1)?.trim().orEmpty()
            val isString = ATTR_STRING_RE.find(pAttrs)
                ?.groupValues?.get(1)?.equals("true", ignoreCase = true) == true
            val valStart = open.range.last + 1
            val valClose = XML_PARAM_CLOSE_RE.find(body, valStart)
            // 闭合标签找不到：**必须抛错**，不能把剩余内容全吞成参数值。
            // 旧写法 `?: body.length` 的后果（实测）：`</｜DSML｜｜ parameter>` 少一条竖线
            // 匹配不上，description 的值变成「正文 + 脏尾巴」，参数看起来还在、实则被污染，
            // 校验层只能报「缺少 description」这类误导性错误。
            if (valClose == null) {
                val rest = body.substring(valStart).trim().take(120)
                throw ToolArgsParseException(
                    "参数 `" + key + "` 没有合法闭合标签。" +
                        "它必须以 `</｜｜DSML｜｜ parameter>` 收尾（两条全角竖线 + parameter 字样）。" +
                        "当前该参数之后的内容是：`" + rest + "`"
                )
            }
            val rawValue = body.substring(valStart, valClose.range.first)
            // 同上：内层循环的游标也必须严格前进。
            p = maxOf(p + 1, valClose.range.last + 1)
            if (key.isEmpty()) continue

            // 值处理：统一 LF；只剥「紧邻标签的首尾换行/空白」——标签本身即边界，
            // 不做整段 trim()，否则多行值（如 content）的内部首尾空行会被静默吃掉。
            // 单行值（无内部换行）额外去掉首尾空白，与中文四行协议口径一致；
            // 多行值保留内部结构（含尾部空行）。不做 XML 实体反转义（协议约定原文直出）。
            var value = rawValue
                .replace("\r\n", "\n").replace('\r', '\n')
                .let { stripOneBoundaryNewline(it) }
                .let { if (it.contains('\n')) it else it.trim() }
            // 属性泄漏：模型把 JSON 里的**下一个键**写进了当前参数的闭合标签，
            // 例如 `<…parameter name="code">…内容", "description": "读文件"}}</…parameter>`。
            // 于是 code 的值尾部粘着 `", "description": "…"}}`，整段 JSON 解析失败，
            // 客户端报 missing required property —— 而真正的问题只是多粘了一截。
            // 判据收得很紧：值本身是 JSON 对象、且尾部多出「引号+逗号+键名」结构才切。
            if (key == "arguments") {
                val cut = trimLeakedJsonTail(value)
                if (cut != null) {
                    value = cut
                    leakedTailNotes.add(
                        "参数 `arguments` 的值尾部粘了下一段 JSON（`" +
                            "…` 之后的内容已丢弃），请确认每个参数各自闭合。"
                    )
                }
            }
            // 兜底：值本身是 JSON 对象，但尾部还挂着 `}` 之类的残料。
            // 只对**看起来是 JSON 对象**的值动手（以 `{` 开头），且必须切完能解析。
            if (value.trimStart().startsWith("{")) {
                val tail = trimTrailingJsonNoise(value)
                if (tail != null) {
                    value = tail
                    leakedTailNotes.add(
                        "参数 `" + key + "` 的值尾部有多余括号，已裁掉后按 JSON 解析。"
                    )
                }
            }
            if (key == "id" && callId.isEmpty()) { callId = value; continue }
            // 冗余的 name 参数：invoke 上已经有 name 属性，模型却又写了一个
            // parameter name="name"。它不是工具参数（真实现场：混进 arguments 后
            // 被 schema 判为多余键，而真正的 code 还在 arguments 包里，客户端报
            // missing required property "code"）。按元数据处理，不进 arguments。
            if (key == "name" && value.trim() == name) continue
            if (!seen.add(key)) {
                throw ToolArgsParseException(
                    "参数 '$key' 在同一个 invoke 里重复出现。每个参数只写一次，请删除多余的那段后重新调用。"
                )
            }
            args[key] = value
            if (isString) stringFlags.add(key)
        }

        // 残留检测：循环正常退出（找不到更多开标签）后，若 body 里仍有 parameter 字样
        // 却没被解析成参数，说明标签写坏了（缺 `<`、缺竖线、属性残缺等）。
        // 必须抛错而不是静默丢弃 —— 静默会让调用带着缺参继续执行，模型也永远不知道哪里写错。
        val consumedEnd = p.coerceAtMost(body.length)
        val leftover = body.substring(consumedEnd)
        // 判据：leftover 里出现了 `parameter` 字样，但**没有**被解析成参数。
        // 只看「有没有 </」不够 —— `</｜｜DSML｜｜ invoke>` 也含 `</`，会让检查失效。
        // 正确判据：leftover 里出现 `parameter` 且该 parameter 开标签没被 XML_PARAM_RE 匹配。
        val leftoverHasParam = leftover.contains("parameter", ignoreCase = true)
        if (leftoverHasParam) {
            val snippet = leftover.trim().take(120)
            throw ToolArgsParseException(
                "参数标签格式不合法，无法解析：`" + snippet + "`。" +
                    "每个参数都必须写成 <｜｜DSML｜｜ parameter name=\"名称\" string=\"true\">值</｜｜DSML｜｜ parameter>，" +
                    "开标签的 `<`、竖线、parameter 字样一个都不能少；" +
                    "闭合标签必须带 parameter 字样（不能只写 </｜｜DSML｜｜>）。"
            )
        }

        // 段体之后紧跟成对 parameter：参数写到了 invoke 闭合标签**外面**。
        // 这种形态解析得出调用，但参数不全 —— 静默丢弃就是真实现场那个缺参下发
        //（客户端报 missing required property）。必须如实抛错，让模型改正。
        if (close != null) {
            val after = effective.substring(close.range.last + 1)
            val nextInvoke = XML_INVOKE_RE.find(after)
            val scope = if (nextInvoke != null) after.substring(0, nextInvoke.range.first) else after
            if (XML_PARAM_RE.containsMatchIn(scope)) {
                throw ToolArgsParseException(
                    "参数写在了 `</｜｜DSML｜｜ invoke>` 之后，不属于任何调用。" +
                        "每个 parameter 都必须夹在 invoke 开标签与闭标签之间；" +
                        "请把全部 parameter 移到 `</｜｜DSML｜｜ invoke>` 之前，" +
                        "并且中间不要出现缺标签名的孤立闭合标签 `</｜｜DSML｜｜>`。"
                )
            }
        }

        if (args.isEmpty() && callId.isEmpty()) continue
        // 格式化补救：arguments 包里装着完整 JSON 对象时展开成顶层参数（无损）。
        val (finalArgs, finalFlags, unwrapNotes) = unwrapArgumentsBag(args, stringFlags)
        segmentRepairNotes.addAll(leakedTailNotes)
        segmentRepairNotes.addAll(unwrapNotes)
        val argsJson = buildArgsJson(finalArgs, finalFlags)
        // 本段的补救说明并入调用方收集器（上层据此合成 __repair_note__ 回喂模型）。
        repairNotes?.addAll(segmentRepairNotes)
        result.add(ToolCallEnvelope(callId, name, argsJson))
    }

    // ── 兜底：没有 invoke 开标签，但 parameter 齐全 ──
    // 实测模型会写成：`<｜｜DSML｜｜ calls>` 后直接跟 `<｜｜DSML｜｜ parameter ...>`，
    // 漏掉了 `<｜｜DSML｜｜ invoke name="X">`。这种形态参数是完整的、可以执行，
    // 但上面按 invoke 切段的逻辑找不到起点，整段会被当成正文（用户可见）。
    // 判据：主循环一个都没解析出来 + 文本里确实有 parameter 标签。
    if (result.isEmpty()) {
        val fallback = parseParamsWithoutInvoke(effective)
        if (fallback != null) {
            result.add(fallback)
            // 兜底路径同样要把「你写错了、我替你展开了」带出去。
            // 不带的话模型永远不知道自己的写法有问题，下一轮照旧 —— 而这条路径
            // 恰恰是「格式不正确的调用被下发」的高发区（漏 invoke 开标签）。
            repairNotes?.addAll(fallbackRepairNotes.get())
        }
    }
    return result
}

/**
 * 没有 invoke 开标签时的兜底解析：把整段 parameter 收集成一个调用。
 *
 * 工具名无法从标签里得到（name 属性在 invoke 上），按参数形状推断：
 *  - 有 `code` 参数 → `run_code`（PTC 只有这一个工具会带 code）
 *  - 否则返回 null（不猜，避免把普通文本误当调用执行）
 */
/**
 * 兜底解析（[parseParamsWithoutInvoke]）产生的补救说明。
 *
 * 用局部变量而不是模块级可变状态：解析可能并发（多个 /v1 请求同时进来），
 * 共享一个 MutableList 会互相串味。
 */
private val fallbackRepairNotes = java.lang.ThreadLocal.withInitial { mutableListOf<String>() }

private fun parseParamsWithoutInvoke(text: String): ToolCallEnvelope? {
    fallbackRepairNotes.get().clear()
    val first = XML_PARAM_RE.find(text) ?: return null
    val args = LinkedHashMap<String, String>()
    val stringFlags = HashSet<String>()
    val seen = HashSet<String>()
    var callId = ""
    var p = first.range.first
    while (true) {
        val open = XML_PARAM_RE.find(text, p) ?: break
        val pAttrs = open.groupValues[1]
        val key = ATTR_NAME_RE.find(pAttrs)?.groupValues?.get(1)?.trim().orEmpty()
        val isString = ATTR_STRING_RE.find(pAttrs)
            ?.groupValues?.get(1)?.equals("true", ignoreCase = true) == true
        val valStart = open.range.last + 1
        val valClose = XML_PARAM_CLOSE_RE.find(text, valStart)
        val rawValue = text.substring(valStart, valClose?.range?.first ?: text.length)
        // 严格前进：兜底路径同样不能原地打转。
        p = maxOf(p + 1, if (valClose != null) valClose.range.last + 1 else text.length)
        if (key.isEmpty()) continue
        val value = rawValue
            .replace("\r\n", "\n").replace('\r', '\n')
            .let { stripOneBoundaryNewline(it) }
            .let { if (it.contains('\n')) it else it.trim() }
        if (key == "id" && callId.isEmpty()) { callId = value; continue }
        if (!seen.add(key)) continue
        args[key] = value
        if (isString) stringFlags.add(key)
    }
    if (args.isEmpty()) return null
    // 先展开 arguments 包，再按**展开后**的参数推断工具名。
    //
    // 顺序错了就会漏：模型写成单个 name="arguments" 且值是 {code,description} 时，
    // 展开前 args 里根本没有 code 键，推断直接返回 null —— 整段被当正文丢掉。
    // 这正是「格式不正确的调用被下发到客户端」那条链路的起点。
    val (finalArgs, finalFlags, unwrapNotes) = unwrapArgumentsBag(args, stringFlags)
    // 兜底路径同样要把「你写错了、我替你展开了」带出去 —— 不带的话模型永远
    // 不知道自己的写法有问题，下一轮照旧。
    fallbackRepairNotes.get().addAll(unwrapNotes)
    // 工具名推断：只有 run_code 会带 code 参数
    val toolName = if (finalArgs.containsKey("code")) "run_code" else return null
    return ToolCallEnvelope(callId, toolName, buildArgsJson(finalArgs, finalFlags))
}



/**
 * 构造 argumentsJson。
 *
 * @param stringFlags 声明了 `string="true"` 的参数名——这些**强制按字符串**输出，
 *   不做标量推断（模型显式声明的类型优先）。
 */
/**
 * 格式化补救：把「整个参数包塞进单个 arguments 参数」展开成顶层参数。
 *
 * 真实现场：模型写成一个参数 name="arguments"，值是完整的
 * `{"code":"…","description":"…"}` JSON 对象 —— 而工具只认顶层参数，
 * 于是 run_code 收到 arguments、没有 code，客户端报 missing required property "code"。
 *
 * 判据从严，避免把**本来就叫 arguments** 的正常参数误展开：
 *  - 存在名为 arguments 的参数；
 *  - 值能被严格解析成 JSON 对象（非数组、非标量）。
 * 满足才展开，否则原样返回，交给后续校验如实报错。
 *
 * 展开是无损的：键与值都来自模型自己写的 JSON，只是层级从「参数里」提到「参数外」。
 */
private fun unwrapArgumentsBag(
    args: LinkedHashMap<String, String>,
    stringFlags: Set<String>,
): Triple<LinkedHashMap<String, String>, Set<String>, List<String>> {
    // 注意：不要求「只有一个参数」。真实现场就是 arguments + description 两个参数，
    // 只展开单参数形态会漏掉它 —— 那正是用户报的那个 missing required property "code"。
    val bag = args["arguments"] ?: return Triple(args, stringFlags, emptyList())
    // 包内容可能被写坏成「不是一个完整对象」：
    //
    // 真实现场（12:24）：
    //   <…parameter name="arguments">true, "code": "const r = …", "description": "…"}</…parameter>
    // 模型把 arguments 的值写成了 `true, "code": …` —— 开头多一个 `true, `，
    // 整体不是合法 JSON。旧实现直接 return，参数原样下发，客户端报 missing required property。
    //
    // 处理顺序：先按整对象解析；失败就**补上外层花括号**再试（模型常把花括号也丢了）。
    val text = bag.trim()
    var obj = runCatching {
        kotlinx.serialization.json.Json.parseToJsonElement(text)
    }.getOrNull() as? kotlinx.serialization.json.JsonObject
    if (obj == null) {
        obj = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement("{" + text + "}")
        }.getOrNull() as? kotlinx.serialization.json.JsonObject
    }
    if (obj == null) {
        // 还不行：把开头的垃圾（`true, ` / `null, ` 之类）剥掉再试一次。
        // 只剥「第一个 `"` 之前、且不含 `:` 的片段」—— 那必然是残渣，不是键名。
        // 注意补花括号时不能再加一个 `}`：值里通常已经带了结尾的 `}`，
        // 再补就成了 `{…}}`，照样非法（第一次实现就栽在这里）。
        val firstQuote = text.indexOf('"')
        if (firstQuote > 0 && !text.substring(0, firstQuote).contains(':')) {
            val rest = text.substring(firstQuote)
            obj = runCatching {
                kotlinx.serialization.json.Json.parseToJsonElement("{" + rest)
            }.getOrNull() as? kotlinx.serialization.json.JsonObject
        }
    }
    val root = obj ?: return Triple(args, stringFlags, emptyList())
    var current = root
    var depth = 0
    while (depth < 3) {
        val inner = current["arguments"]
        // 两种形态都要认：
        //  - `"arguments": "{\"code\":...}"`（字符串里再套 JSON）
        //  - `"arguments": {"code":...}`（直接是对象）
        val next = when (inner) {
            is kotlinx.serialization.json.JsonPrimitive -> inner.content.trim()
                .let { runCatching { kotlinx.serialization.json.Json.parseToJsonElement(it) }.getOrNull() }
            else -> inner
        } as? kotlinx.serialization.json.JsonObject
        if (next == null || next.isEmpty()) break
        current = next
        depth++
    }
    if (current.isEmpty()) return Triple(args, stringFlags, emptyList())
    // 展开后与**其它顶层参数**合并：arguments 里的键优先（那是模型显式包起来的
    // 参数体），外面同名键不覆盖它 —— 两者本该一致，冲突时保留包内值更贴近意图。
    val out = LinkedHashMap<String, String>()
    for ((k, v) in current) {
        out[k] = if (v is kotlinx.serialization.json.JsonPrimitive && v.isString) {
            v.content
        } else {
            v.toString()
        }
    }
    for ((k, v) in args) {
        if (k == "arguments") continue
        if (!out.containsKey(k)) out[k] = v
    }
    // 记账：展开了哪个包、展开了哪些键。补救不是「改对就完事」，
    // 模型必须知道它把参数包写错了 —— 否则下一轮照样这么写。
    //
    // 注意 stringFlags：包内所有键都必须按**字符串**输出。
    // 包里装的是 JSON 值，已经带类型了（`"code": "const a = 1;"` 是字符串）；
    // 再让 inferScalarXml 猜一遍，会把 `true` / `123` / `[...]` 这些内容
    // 当成类型字面量原样吐出去 —— 参数类型就错了（客户端 schema 校验直接挂）。
    val note = "你把工具参数整体包在了单个 `arguments` 参数里（" + args.size +
        " 个参数，展开出 " + out.keys.joinToString(", ") + "）。" +
        "标准写法是每个参数各占一个 <｜｜DSML｜｜ parameter name=\"参数名\"> 标签，不要套 arguments 包。"
    return Triple(out, out.keys, listOf(note))
}

/**
 * 切掉参数值尾部「粘上来的下一段 JSON」。
 *
 * 真实现场：模型把 `code` 的值写成了
 * `{...内容...", "description": "读取过程数据采集细节与VO定义"}}`
 * —— 即把**下一个键**连同引号逗号一起塞进了当前值。整段 JSON 因此解析失败，
 * 客户端报 `missing required property "code"`，看起来像参数丢了，其实只是多粘了一截。
 *
 * 判据刻意收得很紧，只在「值本身是合法 JSON 对象 + 尾部多出 `", "键名":` 结构」时动手：
 * 1. 值能整体解析成 JSON 对象 → 不动（没毛病）；
 * 2. 否则从尾部找 `", "` 或 `","` 的最后一个位置，切掉后能解析成对象 → 采用；
 * 3. 都失败 → 返回 null（不猜，让上层照常报错）。
 */
/**
 * 值以 `{` 开头但尾部挂着多余 `}` 时，从尾部逐个剥括号直到能解析。
 *
 * 与 [trimLeakedJsonTail] 的分工：那个处理「粘了下一个键」，这个处理「多了一层括号」。
 * 两者都只在「剥完能解析成 JSON 对象」时才动手 —— 解析不了就返回 null，不猜。
 */
private fun trimTrailingJsonNoise(value: String): String? {
    val text = value.trim()
    if (!text.startsWith("{")) return null
    if (runCatching { kotlinx.serialization.json.Json.parseToJsonElement(text) }.isSuccess) return null
    var end = text.length
    repeat(3) {
        if (end <= 1) return null
        // 从尾部剥一个 `}` 或空白再试。
        end = text.substring(0, end).trimEnd().let { if (it.endsWith("}")) it.length - 1 else return null }
        val candidate = text.substring(0, end).trimEnd()
        if (runCatching { kotlinx.serialization.json.Json.parseToJsonElement(candidate) }.isSuccess) return candidate
    }
    return null
}

private fun trimLeakedJsonTail(value: String): String? {
    val text = value.trim()
    if (!text.startsWith("{")) return null
    if (runCatching { kotlinx.serialization.json.Json.parseToJsonElement(text) }.isSuccess) return null
    var cut = text.length
    // 最多回退 3 次：模型可能一次粘了两三个键。
    repeat(3) {
        val idx = maxOf(text.lastIndexOf("\", \"", cut - 1), text.lastIndexOf("\",\"", cut - 1))
        if (idx <= 0) return null
        val candidate = text.substring(0, idx)
        // 补上闭合：值被切开时通常还缺 `}`。
        for (suffix in listOf("}", "}}", "}}}")) {
            val fixed = candidate + suffix
            if (runCatching { kotlinx.serialization.json.Json.parseToJsonElement(fixed) }.isSuccess) return fixed
        }
        cut = idx
    }
    return null
}

private fun buildArgsJson(args: LinkedHashMap<String, String>, stringFlags: Set<String>): String {
    val sb = StringBuilder("{")
    var first = true
    for ((k, v) in args) {
        if (!first) sb.append(',')
        first = false
        sb.append('"').append(escapeJsonKeyXml(k)).append("\":")
        sb.append(if (k in stringFlags) jsonString(v) else inferScalarXml(v))
    }
    sb.append('}')
    return sb.toString()
}

/** XML 协议：键做最小 JSON 转义。 */
private fun escapeJsonKeyXml(k: String): String =
    k.replace("\\", "\\\\").replace("\"", "\\\"")

/** XML 协议：把任意文本编成 JSON 字符串字面量。 */
private fun jsonString(v: String): String {
    val escaped = v.replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t")
    return "\"$escaped\""
}

/**
 * XML 协议：标量类型推断（与旧行式标量推断口径一致）。
 *
 * 布尔/整数/小数原样输出；引号包裹的值按 JSON 字面量；其余按字符串自动转义。
 */
private fun inferScalarXml(v: String): String {
    val t = v.trim()
    if (t == "true") return "true"
    if (t == "false") return "false"
    if (t.isNotEmpty() && Regex("^-?\\d+$").matches(t)) return t
    if (t.isNotEmpty() && Regex("^-?\\d+\\.\\d+$").matches(t)) return t
    if (t.length >= 2 && t.startsWith('"') && t.endsWith('"')) return t
    // 数组/对象字面量：模型按工具清单提示写成 JSON 原文，直接原样透传（不包成字符串）
    if (t.length >= 2 && ((t.startsWith('[') && t.endsWith(']')) || (t.startsWith('{') && t.endsWith('}')))) {
        return runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(t)
        }.fold({ t }, { jsonString(v) })
    }
    return jsonString(v)
}

/**
 * 从展示文本中剥离 XML 协议的工具调用段。
 *
 * 与 [stripLineProtocolCalls] 同规则：围栏内原样保留（示例），围栏外整段剥离。
 */
fun stripXmlProtocolCalls(text: String): String {
    if (text.isEmpty()) return text
    val lines = text.lines()
    val ranges = fenceRanges(lines)
    if (ranges.isEmpty()) return stripXmlInText(text)
    val sb = StringBuilder(text.length)
    var i = 0
    while (i < lines.size) {
        val fenced = isFencedLine(i, ranges)
        var j = i
        while (j < lines.size && isFencedLine(j, ranges) == fenced) j++
        val segment = lines.subList(i, j).joinToString("\n")
        sb.append(if (fenced) segment else stripXmlInText(segment))
        if (j < lines.size) sb.append('\n')
        i = j
    }
    return sb.toString()
}

/**
 * 只剥掉值「紧邻标签边界」的一个换行：开标签后若有换行、闭合标签前若有换行，各剥一个。
 *
 * 标签之间的换行属于排版（模型习惯把值另起一行写），不是内容；但**内容自身的**
 * 尾部空行必须保留（如 content 以空行结尾）。用 trim('\n') 会把两者一起吃掉，
 * 这里只精确剥边界那一个。
 */
private fun stripOneBoundaryNewline(v: String): String {
    var s = v
    if (s.startsWith("\n")) s = s.substring(1)
    if (s.endsWith("\n")) s = s.substring(0, s.length - 1)
    return s
}

/**
 * 只裁掉文本首尾的**整行空白**（空行 / 仅空白字符的行），保留行内缩进与行尾空格。
 *
 * 用于剥离调用段后的正文清理：不能用 String.trim()——那会削掉正文本身的缩进，
 * 例如列表项、代码块的起始空格。
 */
internal fun trimBlankLines(text: String): String {
    val lines = text.lines()
    var start = 0
    while (start < lines.size && lines[start].isBlank()) start++
    var end = lines.size
    while (end > start && lines[end - 1].isBlank()) end--
    return lines.subList(start, end).joinToString("\n")
}

/**
 * 格式化补救：抹掉**缺标签名**的孤立 DSML 闭合残片（如 `</｜｜DSML｜｜>`）。
 *
 * 为什么需要：这类残片不会让解析失败（invoke / parameter 仍然成对），但它
 * 夹在参数之间时会**截断 invoke 段体**，把后面的参数挤到段外 —— 真实现场：
 * description 被挤出去，调用带着缺参下发，客户端报 missing required property。
 *
 * 补救是安全且无损的：该残片本身没有语义（DSML 协议里不存在「无标签名的闭合」），
 * 删掉它不会改变任何一个参数的键或值，只是把被挤断的段体重新接上。
 * 语法问题仍会由 checkXmlProtocolSyntax 如实报出（提醒照旧回传模型），
 * 因此补救不等于纵容 —— 模型仍会被告知哪里写错了。
 */
/**
 * 补救痕迹。补救**不是**「改对了就完事」——补救只是把明显写坏的形态尽量救回来，
 * 救得对不对必须让模型知道，也必须继续接受格式校验。每次补救都记一条说明，
 * 由调用方合成 __repair_note__ 回喂模型（模型据此改正下一轮写法）。
 */
/**
 * 自动修复说明的标记前缀。
 *
 * 带这个前缀的 note 表示「缺陷已经就地修好、调用本身有效」。它仍然会被回喂模型
 * （补救不等于纵容），但**不该触发整轮重试** —— 重试换来的只是一次同样的输出，
 * 代价却是一次完整生成（实测 4 次 × 约 15 万 prompt tokens）。
 */
const val DSML_AUTO_FIX_MARK = "【已自动修复】"

/**
 * 从复合的「格式提醒」文本里挑出**还没被修好**的问题。
 *
 * 为什么需要单独一个函数：`__repair_note__` 的内容是一整段拼装文本，
 * 形如「【⚠ 工具调用格式提醒】…已自动修正并执行：\n<问题1>\n<问题2>\n—— 请在下一次…」。
 * 直接 `startsWith(DSML_AUTO_FIX_MARK)` 判断整段是否「已修复」是错的 ——
 * 开头永远是那句包装语，恒不成立，于是补好的缺陷照样进 syntaxIssues、照样触发整轮重试。
 * （现场：00:58 的日志里已经打了「【已自动修复】第 184 行…」，紧接着仍然重试。）
 *
 * 这里按行判定：包装行、自动修复行一律丢弃，剩下的才是**真问题**。
 * 返回空列表 = 这一轮的所有缺陷都已就地修好，调用本身有效，不该重试。
 */
fun residualSyntaxIssues(note: String): List<String> {
    if (note.isBlank()) return emptyList()
    return note.lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .filterNot { it.contains(DSML_AUTO_FIX_MARK) }
        .filterNot { it.startsWith("【⚠") }
        .filterNot { it.startsWith("——") }
}


// （DSML_LEGAL_TAGS 已在文件前部定义，这里直接复用。）

/**
 * 宽松的 DSML 标签匹配：**尖括号前缀可选**。
 *
 * group1 = `<` / `</` / 空串；group2 = 标签名与属性。
 *
 * 之所以要「可选」：现场最常见的坏法是漏掉闭合标签的 `</`，例如
 * `<｜｜DSML｜｜ parameter name="description">读文件｜｜DSML｜｜ parameter>`
 * —— 末尾那个 `｜｜DSML｜｜ parameter>` 严格说不是标签，正则要求 `<` 就永远匹配不到，
 * 于是整段解析失败、连着重试 4 次、最后 502。
 */
private val DSML_LOOSE_TAG_RE = Regex(
    "(</?)?\\s*[|｜]{1,2}\\s*DSML\\s*[|｜]{1,2}\\s*([^<>]*?)>",
    RegexOption.IGNORE_CASE,
)

/**
 * 把「竖线写成了全角 `｜｜`、标签名前面多了空格」的 DSML 归一成标准形态。
 *
 * 真实现场（21:00）：模型输出的是
 *   `<｜｜DSML｜｜ calls>`
 *   `<｜｜DSML｜｜ invoke name="run_code">`
 * 注意 `｜｜` 后面那个**空格**。标准正则 `XML_INVOKE_RE` 是
 * `DSML｜｜\\s*invoke` —— 它其实容忍空格，但 `XML_PARAM_RE` 的段体切分
 * 依赖 invoke 开标签被正确识别；只要有一处不匹配，整段调用就落到
 * 「四套协议都没命中」分支，客户端直接报格式错误。
 *
 * 这里做的是**纯字面归一**：只动竖线与空白，不动任何内容。
 * 归一后仍交给原有解析器，不改变任何解析语义。
 */
private val DSML_TAG_NORMALIZE_RE = Regex(
    "(</?)\\s*(｜{2})\\s*DSML\\s*(｜{2})\\s*([A-Za-z]+)",
    RegexOption.IGNORE_CASE,
)

/**
 * 只做一件事：把「全角双竖线 + DSML + 全角双竖线」后面那个多余空白收成一个空格。
 *
 * 严格保持竖线形态 —— 单竖线 `｜DSML｜` 与 ASCII `||DSML||` 一律不碰，
 * 它们仍由原有解析器按既有规则拒绝（有对应单测守着）。
 */
internal fun normalizeDsmlTagSpacing(text: String): String {
    if (!text.contains("DSML", ignoreCase = true)) return text
    return DSML_TAG_NORMALIZE_RE.replace(text) { m ->
        m.groupValues[1] + m.groupValues[2] + "DSML" + m.groupValues[3] + " " + m.groupValues[4]
    }
}

/**
 * 把整段 DSML 的标签名与属性**之间**的空白收成一个空格。
 *
 * 真实现场（21:00）：模型写的是
 *   `<｜｜DSML｜｜ invoke name="run_code">`
 * 标签名后面那个空格，`XML_INVOKE_RE` 的 `invoke\\b([^>]*)>` 能吃下；
 * 但 `</｜｜DSML｜｜ parameter>` 这类闭合标签里模型常写成
 * `</｜｜DSML｜｜ parameter >`，`XML_PARAM_CLOSE_RE` 的 `\\s*>` 也吃下。
 * 真正卡住的是**属性值里带 `>`**：`name="a>b"` 会让 `[^>]*>` 提前收尾。
 * 这里只做一件事：把标签内部的 `\n` / `\r` 压成空格 ——
 * 模型把长参数拆行写时，标签会跨行，正则按行工作就全乱了。
 */
internal fun collapseDsmlTagNewlines(text: String): String {
    if (!text.contains("DSML", ignoreCase = true)) return text
    return Regex("<[^<>]*DSML[^<>]*>", RegexOption.IGNORE_CASE).replace(text) {
        it.value.replace('\r', ' ').replace('\n', ' ')
    }
}

/** 尾巴开头的标签名（`parameter` / `calls` …）。 */
private val TAG_LEAD_RE = Regex("^\\s*([A-Za-z]+)")

/** 尾巴里是否带 `name=` 属性 —— 开了 name 的一定是开标签，闭合标签从不带属性。 */
private val HAS_NAME_ATTR_RE = Regex("\\bname\\s*=", RegexOption.IGNORE_CASE)

/**
 * 补齐被写坏的 DSML 标签：缺 `<` 的开标签、缺 `</` 的闭合标签。
 *
 * ## 为什么值得做
 * 真实现场（`/v1` 网关，DeepSeek 长上下文）：模型每轮都在参数闭合标签上漏写 `</`，
 * 解析器认不出 → 判「无法解析出任何调用」→ 重试 → 模型再写一遍同样的东西。
 * 连续 4 次、每次约 15 万 prompt tokens，最后 502。这不是模型「改不过来」，
 * 是这段文本只差两个字符就能解析 —— 就地补比整轮重试便宜三个数量级。
 *
 * ## 判定规则（保守，只补两种明确形态）
 * - 有 `<` / `</` 前缀：照常维护嵌套栈，不动文本。
 * - 无前缀 + 尾巴带 `name=` → 开标签，补 `<`。
 * - 无前缀 + 不带 `name=` + 与当前未闭合标签同名 → 闭合标签，补 `</`。
 * - 其余（标签名不认识、嵌套对不上）**一律不动**：交给语法检查器如实报错，
 *   宁可报错也不许把正文改成别的东西。
 *
 * 围栏代码块与行首 `//` 注释行跳过（那是模型在举例或写代码，不是协议）。
 *
 * @return 补齐后的文本 + 说明列表（每条带 [DSML_AUTO_FIX_MARK] 前缀）
 */
fun normalizeBrokenDsmlTags(text: String): Pair<String, List<String>> {
    if (text.isEmpty() || !text.contains("DSML", ignoreCase = true)) return text to emptyList()
    val lines = text.split('\n')
    val fences = fenceRanges(lines)
    val stack = ArrayList<String>()
    val notes = ArrayList<String>()
    val sb = StringBuilder(text.length + 32)
    var lastProtocolLine = -1
    lines.forEachIndexed { idx, line ->
        if (isFencedLine(idx, fences) || line.trimStart().startsWith("//")) {
            sb.append(line)
        } else {
            val fixed = normalizeDsmlLine(line, idx + 1, stack, notes)
            if (line.contains("DSML", ignoreCase = true)) lastProtocolLine = idx
            sb.append(fixed)
        }
        if (idx != lines.lastIndex) sb.append('\n')
    }
    // 收尾：模型常在最后几个闭合标签上逐渐「丢字」，末尾的 calls / invoke 就这么悬着。
    //
    // 只补**容器**（calls / invoke）：它们本身不承载内容，闭合与否不影响语义。
    // 参数（parameter）**绝不自动闭合** —— 那等于把截断的参数内容当成完整值执行
    // （现场就是 code 参数被截断）。这类情况留给语法检查器如实报错，让人/模型看见。
    if (stack.isNotEmpty() && lastProtocolLine >= 0) {
        val appended = ArrayList<String>()
        while (stack.isNotEmpty()) {
            val top = stack.last()
            if (top == "parameter") break
            appended.add("</" + BAR2 + "DSML" + BAR2 + " " + top + ">")
            stack.removeAt(stack.lastIndex)
        }
        if (appended.isNotEmpty()) {
            sb.append('\n').append(appended.reversed().joinToString("\n"))
            notes.add(
                DSML_AUTO_FIX_MARK + "文末缺少 " + appended.size + " 个闭合标签（" +
                    appended.reversed().joinToString(" ") + "），已自动补上"
            )
        }
    }
    return sb.toString() to notes
}

/** DSML 标签两侧的竖线（全角，模型固定这么写）。 */
private const val BAR2 = "｜｜"

/** [normalizeBrokenDsmlTags] 的单行处理；[stack] 跨行维护嵌套关系。 */
private fun normalizeDsmlLine(
    line: String,
    lineNo: Int,
    stack: MutableList<String>,
    notes: MutableList<String>,
): String {
    if (!line.contains("DSML", ignoreCase = true)) return line
    val matches = DSML_LOOSE_TAG_RE.findAll(line).toList()
    if (matches.isEmpty()) return line
    val sb = StringBuilder(line.length + 16)
    var cursor = 0
    for (m in matches) {
        val prefix = m.groupValues[1]
        val tail = m.groupValues[2]
        val tagName = TAG_LEAD_RE.find(tail)?.groupValues?.get(1)?.lowercase()
        // 完全裸的 `｜｜DSML｜｜>`：连标签名都没有。它**永远不可能是合法协议**，
        // 唯一合理解释是「想把当前层收尾，但字全丢了」。栈顶是谁就关谁。
        // 这条不猜标签名，只按嵌套关系关栈顶 —— 猜错了语法检查器照样会报（我们只让它有机会解析）。
        //
        // 两种形态都要认：`｜｜DSML｜｜>`（连 `</` 都没有）和 `</｜｜DSML｜｜>`（有斜线、没名字）。
        // 真实现场 22:42：模型每轮都写成后者；旧实现只处理 prefix 为空的情况，于是
        // 这个残片既补不了、又被语法检查报成「标签名不合法」→ 整条调用作废。
        if (tagName == null && stack.isNotEmpty()) {
            val top = stack.last()
            // 栈顶是谁，决定这条残片该「补名」还是「当噪声删掉」——两者不能一刀切：
            //
            //  · 栈顶是 parameter：参数值不会以 DSML 标签收尾再续写，所以这条残片
            //    只能是该参数的闭合。补名无损，还能把参数救回来（真实现场：模型
            //    每轮都写成 `说明</｜｜DSML｜｜>`，不补就整条调用作废）。
            //  · 栈顶是 invoke / calls：补名会让信封**提前闭合**，后面还没写完的
            //    parameter 全部落到段体之外 → 解析直接报「参数写在了 invoke 之后」
            //    （实测 description 就是这么被挤出去的）。信封层的这条残片没有语义，
            //    删掉才是无损的；真正的 `</… invoke>` 通常就在后面。
            //
            // 只对带 `</` 的显式闭合残片做这个判定。裸的 `｜｜DSML｜｜>` 连斜线都没有，
            // 删不得（可能是一条缺 `<` 的**开**标签），只能按栈顶补。
            val explicitClose = m.groupValues[1].trim() == "</"
            if (explicitClose && top != "parameter") {
                // 原样保留，交给 repairStrayDsmlClosersWithNotes 的剥离步骤
                continue
            }
            // 用**固定前缀**重建，不要拿 m.value 拼：匹配到的原文可能带着 `</`
            // （`</｜｜DSML｜｜>`），也可能什么都没有（`｜｜DSML｜｜>`）。
            // 直接拼 m.value 会得到 `</</｜｜DSML｜｜> parameter>` 这种更坏的东西 ——
            // 第一次实现就是这样，结果参数值尾部多出一个 `/`。
            val rebuilt = "</" + BAR2 + "DSML" + BAR2 + " " + top + ">"
            sb.append(line, cursor, m.range.first).append(rebuilt)
            cursor = m.range.last + 1
            stack.removeAt(stack.lastIndex)
            notes.add(
                DSML_AUTO_FIX_MARK + "第 " + lineNo + " 行的 `" + m.value +
                    "` 缺标签名，已按当前未闭合的 `" + top + "` 补成 `" + rebuilt + "`"
            )
            continue
        }
        // 标签名认不出（空尾巴 / 写成了别的词）：这里不动手，交给语法检查器。
        if (tagName == null || tagName !in DSML_LEGAL_TAGS) continue
        when {
            prefix == "</" -> {
                val at = stack.lastIndexOf(tagName)
                if (at >= 0) while (stack.size > at) stack.removeAt(stack.lastIndex)
            }
            prefix == "<" -> stack.add(tagName)
            else -> {
                val isOpen = HAS_NAME_ATTR_RE.containsMatchIn(tail)
                val isClose = !isOpen && stack.isNotEmpty() && stack.last() == tagName
                if (isOpen) {
                    sb.append(line, cursor, m.range.first).append('<').append(m.value)
                    cursor = m.range.last + 1
                    stack.add(tagName)
                    notes.add(
                        DSML_AUTO_FIX_MARK + "第 " + lineNo + " 行的 `" + m.value +
                            "` 缺开头的 `<`，已按开标签补成 `<" + m.value + "`"
                    )
                } else if (isClose) {
                    sb.append(line, cursor, m.range.first).append("</").append(m.value)
                    cursor = m.range.last + 1
                    stack.removeAt(stack.lastIndex)
                    notes.add(
                        DSML_AUTO_FIX_MARK + "第 " + lineNo + " 行的 `" + m.value +
                            "` 缺开头的 `</`，已按闭合标签补成 `</" + m.value + "`"
                    )
                }
            }
        }
    }
    if (cursor == 0) return line
    sb.append(line, cursor, line.length)
    return sb.toString()
}

fun repairStrayDsmlClosers(text: String): String = repairStrayDsmlClosersWithNotes(text).first

fun repairStrayDsmlClosersWithNotes(text: String): Pair<String, List<String>> {
    if (text.isEmpty() || !text.contains("DSML", ignoreCase = true)) return text to emptyList()

    // ── 第一步：整体补齐被流式分片切碎的标签 ──
    // 真实现场：SSE 逐片下发 `</` `｜` `｜` `DS` `ML` `｜` `｜` ` calls` `>`，
    // 有的客户端在拼装时把跨片的 `<` 或全角竖线弄丢，最终文本变成
    // `</｜｜DSML｜｜ calls>` 少一个字符，或 `｜｜DSML｜｜ parameter>` 没有开头的 `<`。
    // 这类残片让**每一个**参数都解析失败，模型连续重试 4 次同样报错。
    //
    // 补齐是无损的：只补缺失的 `<` / `</`，标签名与内容原样保留；
    // 补过的地方会记一条说明（见 [DSML_AUTO_FIX_MARK]），补救不等于纵容。
    //
    // 注意：这一步**不会**再盲目把缺标签名的闭合残片补到信封上 ——
    // 那会提前闭合 invoke、把后续参数挤出段体（见 normalizeBrokenDsmlTags 里的栈顶判定）。
    val (normalized, normalizeNotes) = normalizeBrokenDsmlTags(text)
    val lines = normalized.split('\n')
    val fences = fenceRanges(lines)
    val sb = StringBuilder(text.length)
    val notes = mutableListOf<String>()

    // ── 第二步：剥掉信封层剩余的孤立闭合残片 ──
    // 上一步只对「栈顶是 parameter」的残片补名；留在信封层的那些到这里统一删掉。
    // 它们本身没有任何语义（DSML 里不存在无标签名的闭合），删掉不影响任何参数。
    lines.forEachIndexed { idx, line ->
        if (isFencedLine(idx, fences) || line.trimStart().startsWith("//")) {
            sb.append(line)
        } else {
            // 只删「竖线之间没有标签名」的闭合残片：</｜｜DSML｜｜>
            val cleaned = STRAY_CLOSER_RE.replace(line, "")
            if (cleaned != line) {
                notes.add(
                    "第 " + (idx + 1) + " 行有多余的孤立闭合标签 </｜｜DSML｜｜>（缺标签名），" +
                        "已忽略该残片；标准写法是 </｜｜DSML｜｜ parameter> 或 </｜｜DSML｜｜ invoke>"
                )
            }
            sb.append(cleaned)
        }
        sb.append('\n')
    }
    return sb.toString() to (normalizeNotes + notes)
}

/** 缺标签名的孤立闭合残片：`</｜｜DSML｜｜>`（可有任意空白、1~2 条竖线）。 */
private val STRAY_CLOSER_RE = Regex(
    "</[|｜]{1,2}\\s*DSML\\s*[|｜]{1,2}\\s*>",
    RegexOption.IGNORE_CASE,
)

/** 在无围栏片段里剥离 XML 调用段：从 invoke 开标签吃到对应闭合标签。 */
private fun stripXmlInText(text: String): String {
    if (!XML_OPEN_PREFIX.containsMatchIn(text)) return text
    var result = text
    // 先整段移除 calls/result 信封：模型常把参数直接塞进 calls（漏写 invoke 开标签），
    // 那种形态下 while 里的 invoke 匹配会直接 break，随后的「清孤立标签」只删标签、
    // 把标签之间的参数值（整段代码）留在正文里 —— 正是用户看到的"代码泄漏"。
    result = XML_ENVELOPE_RE.replace(result, "")
    // 再处理「完全无 invoke」的形态：模型会把 parameter 直接写出来，
    // 既没有 calls 信封也没有 invoke 开标签。此时下面 while 找不到起点、
    // 「清孤立标签」又只删标签不删内容 —— 参数值（整段代码）就留在正文里。
    if (!XML_INVOKE_RE.containsMatchIn(result) && XML_PARAM_RE.containsMatchIn(result)) {
        // 从第一个 parameter 起整段切除到文本末尾：这段全是协议载荷，没有展示价值。
        val firstParam = XML_PARAM_RE.find(result)
        if (firstParam != null) {
            val lineStart = result.lastIndexOf('\n', firstParam.range.first) + 1
            result = result.substring(0, lineStart)
        }
    }
    // 剥离循环：每轮必须让 result **变短**，否则就是死循环。
    // 旧写法在 cutEnd == 0 或 lineStart == invoke.range.first 时会原地不动。
    while (true) {
        val before = result.length
        val invoke = XML_INVOKE_RE.find(result) ?: break
        val lineStart = result.lastIndexOf('\n', invoke.range.first) + 1
        val close = XML_INVOKE_CLOSE_RE.find(result, invoke.range.last + 1)
        val cutEnd = if (close != null) close.range.last + 1 else result.length
        // 只裁掉调用段前后各自残留的整行空白，不整段 trim()——
        // 反复 trim() 会削掉正文首尾的缩进/空行（列表项、代码块等）。
        result = trimBlankLines(result.substring(0, lineStart) + result.substring(cutEnd))
        // 兜底：万一某轮没让字符串变短（cutEnd/lineStart 计算退化），强制前进一步，
        // 宁可少剥一段也不能卡死 —— 这个函数在解析与剥离两条热路径上都会被调用。
        if (result.length >= before) {
            result = result.substring(invoke.range.last + 1)
        }
    }
    // 信封整段移除**先于**清孤立标签：calls/result 里的内容本身没有展示价值，
    // 只删标签会把标签之间的裸文本留在气泡里。
    result = XML_ENVELOPE_RE.replace(result, "")
    // 残留的孤立 DSML 标签（如模型写坏的闭合行）也一并清掉，避免泄漏到气泡
    result = XML_ANY_TAG_RE.replace(result, "")
    return trimBlankLines(result)
}

/** 文本里是否含 XML 协议的工具调用（供上层决定走哪套解析器）。 */
fun containsXmlProtocolCalls(text: String): Boolean = XML_OPEN_PREFIX.containsMatchIn(text)

// ───────────── 简化标签协议：<run_code><code>…</code></run_code> ─────────────
//
// 与上面的 DSML 协议是两套不同的写法。模型在 PTC（只暴露 run_code）场景下会用：
//   <run_code>
//   <code>console.log(1);</code>
//   <description>打印</description>
//   </run_code>
//
// 特点：外层标签名 = 工具名；内层 <参数名>值</参数名>，标签名即参数名；无 name 属性、无 callId。
// 若不解析，用户会看到这段标签却什么都没发生 —— 调用被静默丢弃。
// 与 DSML 协议同规则：围栏内、// 前缀行一律视为示例。

private val SIMPLE_TOOL_OPEN_RE = Regex("<([a-zA-Z_][\\w-]*)\\s*>")

// 不该被当工具名的标签（HTML 常见标签 + DSML 协议标签）。
private val SIMPLE_TOOL_DENY = setOf(
    "invoke", "parameter", "calls", "result",
    // 模型把工具调用写成 `<{JSON 对象}>` 时，JSON 里的键名会被当成标签名：
    // `<{"name": "run_code", "arguments": {...}}>` 会被切成 `name` / `arguments`
    // 两个假调用，客户端收到一条没有 code 的调用（missing required property）。
    // 这两个键在真实协议里从不作为标签名出现，直接挡掉。
    "name", "arguments", "tool_calls", "function", "content",
    // 注意：不列 code —— 它是 run_code 的核心参数名，当 HTML 标签跳过会丢掉整个程序体。
    "b", "i", "u", "p", "br", "div", "span", "pre", "em", "strong",
    "ul", "ol", "li", "table", "tr", "td", "th", "h1", "h2", "h3", "h4", "h5", "h6",
    "a", "img", "blockquote", "hr", "details", "summary", "think", "thinking",
)

private fun simpleParamRe(name: String) = Regex(
    "<" + Regex.escape(name) + "\\s*>(.*?)</" + Regex.escape(name) + "\\s*>",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)

/** 解析简化标签协议的工具调用。knownTools 非空时只认其中的名字。 */
/**
 * 兜底：从文本里找出「看起来是工具调用」的裸 JSON 对象（没有 DSML 外壳）。
 *
 * ## 什么时候会走到这里
 * 主路径 [parseToolCallJsonProtocol] 已经能认裸 JSON 了（指南要求模型写的就是它），
 * 这里只处理主路径认不出的边角形态 —— 典型是外面套了尖括号：
 * ```
 * <{"name": "run_code", "arguments": {"code": "..."}}>
 * ```
 * 主路径按 `{` 配对扫描其实也能命中，但剥壳逻辑（stripJsonProtocolCalls）算区间时
 * 会被外面的 `<` `>` 干扰；这里用一个**独立的、只看括号**的扫描兜住。
 *
 * 判据收得很紧（宁可漏，也不把正文里的配置片段当调用执行）：
 * - 必须是合法 JSON 对象；
 * - 必须有非空字符串 `name`；
 * - `arguments` 必须是对象或可解析成对象的字符串。
 */
fun parseBareJsonToolCalls(text: String): List<ToolCallEnvelope> {
    if (text.isEmpty() || !text.contains("\"name\"")) return emptyList()
    val out = mutableListOf<ToolCallEnvelope>()
    var from = 0
    while (from < text.length) {
        val start = text.indexOf('{', from)
        if (start < 0) break
        val obj = extractBalancedJsonObject(text, start) ?: run {
            from = start + 1
            null
        } ?: continue
        from = start + obj.length
        val parsed = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(obj)
        }.getOrNull() as? kotlinx.serialization.json.JsonObject ?: continue
        val name = (parsed["name"] as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it !is kotlinx.serialization.json.JsonNull }
            ?.content?.trim().orEmpty()
        if (name.isEmpty()) continue
        val rawArgs = parsed["arguments"] ?: parsed["parameters"] ?: continue
        val argsObj = when (rawArgs) {
            is kotlinx.serialization.json.JsonObject -> rawArgs
            is kotlinx.serialization.json.JsonPrimitive -> runCatching {
                kotlinx.serialization.json.Json.parseToJsonElement(rawArgs.content.trim())
            }.getOrNull() as? kotlinx.serialization.json.JsonObject
            else -> null
        } ?: continue
        if (argsObj.isEmpty()) continue
        val callId = (parsed["id"] as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it !is kotlinx.serialization.json.JsonNull }
            ?.content.orEmpty()
        out.add(ToolCallEnvelope(callId, name, argsObj.toString()))
    }
    return out
}

/** 从 [start] 处的 `{` 开始，按括号配对切出一个完整 JSON 对象（跳过字符串里的括号）。 */
private fun extractBalancedJsonObject(text: String, start: Int): String? {
    if (start >= text.length || text[start] != '{') return null
    var depth = 0
    var inString = false
    var escaped = false
    for (i in start until text.length) {
        val ch = text[i]
        if (inString) {
            when {
                escaped -> escaped = false
                ch == '\\' -> escaped = true
                ch == '"' -> inString = false
            }
            continue
        }
        when (ch) {
            '"' -> inString = true
            '{' -> depth++
            '}' -> {
                depth--
                if (depth == 0) return text.substring(start, i + 1)
            }
        }
    }
    return null
}

fun parseSimpleTagToolCalls(
    text: String,
    knownTools: Set<String> = emptySet(),
): List<ToolCallEnvelope> {
    if (text.isEmpty()) return emptyList()
    val lines = text.lines()
    val fenced = fenceRanges(lines)
    val effective = buildString {
        lines.forEachIndexed { idx, line ->
            if (isFencedLine(idx, fenced) || line.trimStart().startsWith("//")) append('\n')
            else append(line).append('\n')
        }
    }

    val out = mutableListOf<ToolCallEnvelope>()
    var from = 0
    while (true) {
        val open = SIMPLE_TOOL_OPEN_RE.find(effective, from) ?: break
        val name = open.groupValues[1]
        val allowed = if (knownTools.isNotEmpty()) name in knownTools
                      else name.lowercase() !in SIMPLE_TOOL_DENY
        if (!allowed) { from = open.range.last + 1; continue }

        val closeRe = Regex("</" + Regex.escape(name) + "\\s*>", RegexOption.IGNORE_CASE)
        val close = closeRe.find(effective, open.range.last + 1)
        if (close == null) { from = open.range.last + 1; continue }

        val body = effective.substring(open.range.last + 1, close.range.first)
        from = close.range.last + 1

        val args = LinkedHashMap<String, String>()
        val innerOpen = Regex("<([a-zA-Z_][\\w-]*)\\s*>")
        var q = 0
        while (true) {
            val io = innerOpen.find(body, q) ?: break
            val key = io.groupValues[1]
            // 内层标签名就是参数名，不受 HTML 拒绝名单限制
            // （否则 code / summary 这类参数名会被误跳过）。
            val m = simpleParamRe(key).find(body, io.range.first)
            if (m == null) { q = io.range.last + 1; continue }
            args[key] = m.groupValues[1].replace("\r\n", "\n").replace('\r', '\n')
            q = m.range.last + 1
        }

        if (args.isEmpty()) continue
        // 兜底：模型把整个调用写成了 `<{JSON}>`（标签名就是 JSON 文本）。
        // 简化标签正则只认 `[a-zA-Z_]` 开头的名字，所以这种形态走不到这里；
        // 真正会漏的是「JSON 里的键名被当成标签名」—— 已由 SIMPLE_TOOL_DENY 挡住。
        // 这里再补一道：参数里出现 arguments 包时按标准形态展开。
        val (finalArgs, finalFlags, _) = unwrapArgumentsBag(args, args.keys)
        // 这些标签是纯文本容器，没有类型声明，参数一律按字符串。
        out.add(ToolCallEnvelope("", name, buildArgsJson(finalArgs, finalFlags)))
    }
    return out
}

/** 剥离简化标签的工具调用段（供气泡展示用）。 */
fun stripSimpleTagToolCalls(text: String, knownTools: Set<String> = emptySet()): String {
    if (text.isEmpty()) return text
    var out = text
    for (env in parseSimpleTagToolCalls(text, knownTools)) {
        val re = Regex(
            "<" + Regex.escape(env.name) + "\\s*>.*?</" + Regex.escape(env.name) + "\\s*>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        out = re.replaceFirst(out, "")
    }
    return trimBlankLines(out)
}

/** 文本里是否含简化标签协议的工具调用。 */
fun containsSimpleTagToolCalls(text: String, knownTools: Set<String> = emptySet()): Boolean =
    parseSimpleTagToolCalls(text, knownTools).isNotEmpty()

// ───────────── 语法检查：给模型可行动的精确报错 ─────────────

/**
 * 一条语法问题。
 *
 * @param line 1-based 行号；0 表示整段级问题（无具体行）
 * @param column 1-based 列号；0 表示整段级问题
 * @param message 面向模型的说明：哪里错、应该怎么写
 * @param snippet 出问题的原文片段（截断到 80 字符）
 */
data class XmlSyntaxIssue(
    val line: Int,
    val column: Int,
    val message: String,
    val snippet: String,
) {
    override fun toString(): String = if (line > 0) {
        "第 " + line + " 行第 " + column + " 列：" + message + "；原文：`" + snippet + "`"
    } else {
        message + "（整段）"
    }
}

/**
 * 检查 DSML 标签的语法，返回所有问题（空列表 = 没发现问题）。
 *
 * 只查**确定写错的形态**，不猜意图：
 *  1. 竖线数量不足（标准是各两条）；
 *  2. 标签缺开头的 `<`；
 *  3. `invoke` 缺 name 属性；
 *  4. `parameter` 缺 name 属性；
 *  5. `calls` / `invoke` 有开无闭。
 *
 * 不做「应该有几个参数」这类语义判断 —— 那属于工具 schema 校验。
 */
fun checkXmlProtocolSyntax(text: String): List<XmlSyntaxIssue> {
    if (text.isEmpty()) return emptyList()
    if (!text.contains("DSML", ignoreCase = true)) return emptyList()

    val issues = mutableListOf<XmlSyntaxIssue>()
    val lines = text.lines()
    // 围栏内 / 行首双斜杠 = 示例，不参与语法检查（与 parseToolCallXmlProtocol 同一豁免）。
    // 缺这一层的话，正文里贴一段坏格式示例会被当成真调用报错。
    val fences = fenceRanges(lines)

    // 只检查**协议段**：从第一个含 DSML 的行到最后一个含 DSML 的行。
    // 扫全文会把模型解释格式时写的示例、以及工具参数里的正则字面量当成标签误报。
    val protoIdx = lines.indices.filter { lines[it].contains("DSML", ignoreCase = true) }
    if (protoIdx.isEmpty()) return emptyList()
    val protoFrom = protoIdx.first()
    val protoTo = protoIdx.last()

    val tagRe = Regex("""(<?)(/?)([|｜]+)\s*DSML\s*([|｜]+)\s*(calls|invoke|parameter|result)\b([^>]*)>?""", RegexOption.IGNORE_CASE)

    var callsOpen = 0
    var callsClose = 0
    var invokeOpen = 0
    var invokeClose = 0

    for (idx in protoFrom..protoTo) {
        if (isFencedLine(idx, fences)) continue
        val line = lines[idx]
        if (line.trimStart().startsWith("//")) continue
        val lineNo = idx + 1
        // 无标签名的闭合残片：`</｜｜DSML｜｜>`（缺 parameter 字样）。
        // tagRe 要求标签名，匹配不到它，必须单独查。
        val bareCloseRe = Regex("""</[|｜]+\\s*DSML\\s*[|｜]+\\s*>""", RegexOption.IGNORE_CASE)
        var bc = bareCloseRe.find(line)
        while (bc != null) {
            issues.add(XmlSyntaxIssue(lineNo, bc.range.first + 1,
                "闭合标签缺少 parameter/invoke/calls 字样（标准写法 `</｜｜DSML｜｜ parameter>`）",
                line.trim().take(80)))
            bc = bareCloseRe.find(line, bc.range.last + 1)
        }

        var m = tagRe.find(line)
        while (m != null) {
            val hasLt = m.groupValues[1] == "<"
            val isClose = m.groupValues[2] == "/"
            val barsBefore = m.groupValues[3].length
            val barsAfter = m.groupValues[4].length
            val tagName = m.groupValues[5].lowercase()
            val attrs = m.groupValues[6]
            val col = m.range.first + 1
            val snippet = line.trim().take(80)

            if (!hasLt) {
                issues.add(XmlSyntaxIssue(lineNo, col,
                    "标签缺少开头的 `<`（标准写法 `<｜｜DSML｜｜ " + tagName + ">`）", snippet))
            }
            if (barsBefore < 2 || barsAfter < 2) {
                issues.add(XmlSyntaxIssue(lineNo, col,
                    "竖线数量不足（此处 " + barsBefore + " 条与 " + barsAfter + " 条，标准是各两条全角 ｜）", snippet))
            }
            when (tagName) {
                "calls" -> if (isClose) callsClose++ else callsOpen++
                "invoke" -> {
                    if (isClose) invokeClose++ else {
                        invokeOpen++
                        if (!attrs.contains("name")) {
                            issues.add(XmlSyntaxIssue(lineNo, col,
                                "`invoke` 缺少 name 属性（应写成 `<｜｜DSML｜｜ invoke name=\"工具名\">`）", snippet))
                        }
                    }
                }
                "parameter" -> if (!isClose && !attrs.contains("name")) {
                    issues.add(XmlSyntaxIssue(lineNo, col,
                        "`parameter` 缺少 name 属性（应写成 `<｜｜DSML｜｜ parameter name=\"参数名\">`）", snippet))
                }
            }
            m = tagRe.find(line, m.range.last + 1)
        }

        // 标签名必须合法：竖线之后应为 calls / invoke / parameter / result。
        // 这一步专抓「主体调用能解析、尾部残片写坏」的情形 —— 解析成功不等于格式正确。
        // 推进语句必须先算好，不能用 `continue` 跳过 —— 那样 tail 原地不动，形成死循环。
        var tail = DSML_TAG_TAIL_RE.find(line)
        while (tail != null) {
            val next = DSML_TAG_TAIL_RE.find(line, tail.range.last + 1)
            val after = tail.groupValues[1].trim()
            val head = after.split(" ").firstOrNull().orEmpty().lowercase()
            // 标签名整个丢了（`</｜｜DSML｜｜>` / `｜｜DSML｜｜>`）：照样要报，只是文案要能行动。
            //
            // 曾经这里直接 `continue` 吞掉，理由是「报了会触发整轮重试」。那个假设与调用方
            // 的实际契约相反：DeepSeekApi 在**解析成功**时把语法问题只当作 __repair_note__
            // 回传（「调用本身是好的，没必要让客户端重试」），失败时也不过是给报错补详情。
            // 吞掉的后果是真实的：会话页照样能出结果，模型永远不知道尾部写坏了，
            // 现场那个「每轮都写残片」的模型就再也没机会被纠正（静默修复 = 训练坏习惯）。
            //
            // ⚠️ 报错之前必须先把 tail 推进到 next。continue 会跳过循环末尾的 `tail = next`，
            // tail 停在原地 → 同一行被无限重扫，检查线程 100% CPU 卡死
            // （thread dump 实测停在 StringsKt.trim / MatcherMatchResult.groupValues，
            //  整模块测试跑了 9 分钟零输出）。这条注释原本就写着，代码却亲手犯过一次。
            if (head.isEmpty()) {
                issues.add(
                    XmlSyntaxIssue(
                        lineNo, tail.range.first + 1,
                        "孤立闭合标签缺少标签名（写成了 `" + tail.value.take(40) + "`）。" +
                            "DSML 里不存在「无标签名的闭合」，必须写明收的是哪一个：" +
                            "</｜｜DSML｜｜ parameter> / </｜｜DSML｜｜ invoke> / </｜｜DSML｜｜ calls>。",
                        line.trim().take(80),
                    )
                )
                tail = next
                continue
            }
            val ok = DSML_LEGAL_TAGS.any { head == it || head.startsWith(it) }
            if (!ok) {
                issues.add(
                    XmlSyntaxIssue(
                        lineNo, tail.range.first + 1,
                        "DSML 标签名不合法（写成了 `" + tail.groupValues[1].trim().take(40) + "`）。" +
                            "竖线之后必须是 calls / invoke / parameter / result 之一；" +
                            "闭合标签要写成斜线紧贴尖括号、标签名在竖线之后。",
                        line.trim().take(80),
                    )
                )
            }
            tail = next
        }

        // 整行没有 `<` 但出现 DSML 标签：缺开头的尖括号
        if (!line.contains("<")) {
            val loose = Regex("""[|｜]{1,2}\s*DSML\s*[|｜]{1,2}\s*(calls|invoke|parameter|result)\b""", RegexOption.IGNORE_CASE).find(line)
            if (loose != null) {
                issues.add(XmlSyntaxIssue(lineNo, loose.range.first + 1,
                    "标签缺少开头的 `<`（这一行有 DSML 标签但没有尖括号）", line.trim().take(80)))
            }
        }
    }

    // 配对检查：只报「有开无闭」
    if (callsOpen > callsClose) {
        issues.add(XmlSyntaxIssue(0, 0,
            "`calls` 有 " + callsOpen + " 个开标签但只有 " + callsClose + " 个闭合（应以 `</｜｜DSML｜｜ calls>` 收尾）", ""))
    }
    if (invokeOpen > invokeClose) {
        issues.add(XmlSyntaxIssue(0, 0,
            "`invoke` 有 " + invokeOpen + " 个开标签但只有 " + invokeClose + " 个闭合（每个 invoke 都要 `</｜｜DSML｜｜ invoke>` 收尾）", ""))
    }
    return issues
}
