package com.mcp.toolbox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 自定义「工具解析器」解析模板的测试。
 *
 * 锁定四件容易回归的事：
 *  1) 模板既是解析规则、也是给模型看的格式约定（[CustomToolParser.formatGuide]）；
 *  2) 未命中 / 非法模板一律回落（[CustomToolParser.parse] 返回空列表），绝不吞掉调用；
 *  3) 旧档案里的自然语言「工具结果格式」说明判为非模板，保持旧行为；
 *  4) 剥离只删合法调用段且精确截到参数 JSON 配平处，不吞后面的正文。
 */
class CustomToolParserTest {

    private val single = """
        这是调用
        read_file
        轮次
        call_1
        数据
        {"path": "/sdcard/x.txt", "start_line": 10}
    """.trimIndent()

    @Test
    fun `默认模板解析单条中文四行调用`() {
        assertTrue(CustomToolParser.isTemplate(CustomToolParser.DEFAULT_TEMPLATE))
        val calls = CustomToolParser.parse(CustomToolParser.DEFAULT_TEMPLATE, single)
        assertEquals(1, calls.size)
        assertEquals("read_file", calls[0].name)
        assertEquals("call_1", calls[0].callId)
        assertTrue(calls[0].argumentsJson.contains("start_line"))
    }

    @Test
    fun `默认模板解析并行多调用`() {
        val text = """
            这是调用
            read_file
            轮次
            call_1
            数据
            {"path": "/a"}
            这是调用
            write_file
            轮次
            call_2
            数据
            {"path": "/b", "content": "第一行\n第二行"}
        """.trimIndent()
        val calls = CustomToolParser.parse(CustomToolParser.DEFAULT_TEMPLATE, text)
        assertEquals(2, calls.size)
        assertEquals("read_file" to "call_1", calls[0].name to calls[0].callId)
        assertEquals("write_file" to "call_2", calls[1].name to calls[1].callId)
        assertTrue(calls[1].argumentsJson.contains("第一行"))
    }

    @Test
    fun `args 内含嵌套花括号与转义不截断`() {
        val text = """
            这是调用
            run_code
            轮次
            call_9
            数据
            {"code": "var r = {a:1}; return r;", "description": "含花括号的字符串"}
        """.trimIndent()
        val calls = CustomToolParser.parse(CustomToolParser.DEFAULT_TEMPLATE, text)
        assertEquals(1, calls.size)
        assertTrue(calls[0].argumentsJson.contains("含花括号的字符串"))
    }

    @Test
    fun `args 后跟作用段与正文时只截到参数 JSON`() {
        val text = single + "\n作用\n读取文件\n\n下面是我的说明正文。"
        val calls = CustomToolParser.parse(CustomToolParser.DEFAULT_TEMPLATE, text)
        assertEquals(1, calls.size)
        assertEquals("read_file", calls[0].name)
        // 参数 JSON 干净，不含「作用」或正文
        assertTrue(calls[0].argumentsJson.contains("start_line"))
        assertFalse(calls[0].argumentsJson.contains("作用"))
        assertFalse(calls[0].argumentsJson.contains("说明正文"))
        // 剥离后正文必须保留
        val stripped = CustomToolParser.strip(CustomToolParser.DEFAULT_TEMPLATE, text)
        assertTrue(stripped.contains("下面是我的说明正文"), "剥离不得吞掉调用段之后的正文")
    }

    @Test
    fun `自定义占位符样板可改标签与字段顺序`() {
        val tpl = """
            # 自定义格式：工具名在前、参数在后
            TOOL {{name}}
            ID {{id}}
            ARGS {{args}}
        """.trimIndent()
        assertTrue(CustomToolParser.isTemplate(tpl))
        val text = """
            TOOL read_file
            ID call_7
            ARGS {"path":"/x"}
        """.trimIndent()
        val calls = CustomToolParser.parse(tpl, text)
        assertEquals(1, calls.size)
        assertEquals("read_file" to "call_7", calls[0].name to calls[0].callId)
        assertTrue(calls[0].argumentsJson.contains("/x"))
    }

    @Test
    fun `regex 原生正则按位置捕获组解析`() {
        // `regex:` 单独一行；模型应输出的格式说明写在 # 注释行里，正则体只留非注释行。
        val tpl = """
            regex:
            # 用 TOOL <名字> ARGS <参数 JSON> 的格式输出调用
            (?m)^TOOL\s+(\S+)\s+ARGS\s+(\{[\s\S]*?\})\s*$
        """.trimIndent()
        assertTrue(CustomToolParser.isTemplate(tpl))
        val calls = CustomToolParser.parse(tpl, """TOOL read_file ARGS {"path":"/x"}""")
        assertEquals(1, calls.size)
        assertEquals("read_file", calls[0].name)
        assertTrue(calls[0].argumentsJson.contains("/x"))
    }

    @Test
    fun `regex 模式拒绝命名组与捕获组不足`() {
        assertFalse(CustomToolParser.isTemplate("regex: (?<name>\\S+) (?<args>\\{.*\\})"))
        assertFalse(CustomToolParser.isTemplate("regex: (\\S+)"))
        assertFalse(CustomToolParser.isTemplate("regex: ((("))
    }

    @Test
    fun `旧档案自然语言结果格式说明判为非模板`() {
        val old = "### 工具结果格式\n工具执行完毕后，系统会把结果按下面的格式回传给你……"
        assertFalse(CustomToolParser.isTemplate(old))
        assertTrue(CustomToolParser.parse(old, single).isEmpty(), "非模板不应参与解析")
        assertEquals(single, CustomToolParser.strip(old, single), "非模板不应剥离正文")
    }

    @Test
    fun `空白或非法模板安全回落`() {
        assertTrue(CustomToolParser.parse(null, single).isEmpty())
        assertTrue(CustomToolParser.parse("", single).isEmpty())
        assertTrue(CustomToolParser.parse("   ", single).isEmpty())
        // 只有 name、缺 args → 编译失败 → 非模板
        assertFalse(CustomToolParser.isTemplate("调用 {{name}}"))
        assertEquals(single, CustomToolParser.strip("调用 {{name}}", single))
    }

    @Test
    fun `模板未命中时不吞调用段`() {
        val text = "这是一段完全正常的自然语言回复，没有任何调用。"
        assertTrue(CustomToolParser.parse(CustomToolParser.DEFAULT_TEMPLATE, text).isEmpty())
        assertEquals(text, CustomToolParser.strip(CustomToolParser.DEFAULT_TEMPLATE, text))
    }

    @Test
    fun `围栏内的格式示例不执行也不剥离`() {
        val text = """
            下面是调用格式示例：
            ```
            这是调用
            read_file
            轮次
            call_1
            数据
            {"path":"/x"}
            ```
            请照着写。
        """.trimIndent()
        assertTrue(CustomToolParser.parse(CustomToolParser.DEFAULT_TEMPLATE, text).isEmpty(),
            "围栏内的示例不应被解析成真调用")
        assertEquals(text, CustomToolParser.strip(CustomToolParser.DEFAULT_TEMPLATE, text),
            "围栏内的示例是给用户看的，不应被剥离")
    }

    @Test
    fun `双斜杠演示行不执行`() {
        val text = """
            // 这是调用
            // read_file
            // 轮次
            // call_1
            // 数据
            // {"path":"/x"}
            这是演示，不要执行。
        """.trimIndent()
        assertTrue(CustomToolParser.parse(CustomToolParser.DEFAULT_TEMPLATE, text).isEmpty())
    }

    @Test
    fun `围栏示例与真调用混排时只解析真调用`() {
        val text = """
            示例：
            ```
            这是调用
            read_file
            轮次
            call_1
            数据
            {"path":"/demo"}
            ```
            真实调用：
            这是调用
            write_file
            轮次
            call_2
            数据
            {"path":"/real"}
        """.trimIndent()
        val calls = CustomToolParser.parse(CustomToolParser.DEFAULT_TEMPLATE, text)
        assertEquals(1, calls.size)
        assertEquals("write_file", calls[0].name)
        val stripped = CustomToolParser.strip(CustomToolParser.DEFAULT_TEMPLATE, text)
        assertTrue(stripped.contains("/demo"), "围栏内示例应保留")
        assertFalse(stripped.contains("/real"), "真调用段应被剥离")
    }

    @Test
    fun `formatGuide 渲染出示例与占位符说明`() {
        val guide = CustomToolParser.formatGuide(CustomToolParser.DEFAULT_TEMPLATE)
        assertTrue(guide.contains("最高优先级"))
        assertTrue(guide.contains("read_file"), "样板里的 {{name}} 应替换为示例值")
        assertTrue(guide.contains("call_1"), "样板里的 {{id}} 应替换为示例值")
        assertTrue(guide.contains("path"), "样板里的 {{args}} 应替换为示例 JSON")
        assertTrue(guide.contains("工具结果仍由系统按既有协议格式回传"), "需声明返回侧不受模板影响")
    }

    @Test
    fun `formatGuide 对 regex 模板展示注释里的格式约定`() {
        val tpl = """
            regex:
            # 用 TOOL <名字> ARGS <参数 JSON> 的格式输出
            (?m)^TOOL\s+(\S+)\s+ARGS\s+(\{[\s\S]*?\})\s*$
        """.trimIndent()
        val guide = CustomToolParser.formatGuide(tpl)
        assertTrue(guide.contains("格式约定"))
        assertTrue(guide.contains("TOOL <名字>"))
    }

    @Test
    fun `以占位符开头的模板不会把行首锚插到正则中间`() {
        val tpl = """
            {{name}} | {{args}}
        """.trimIndent()
        assertTrue(CustomToolParser.isTemplate(tpl))
        val calls = CustomToolParser.parse(tpl, """read_file | {"path":"/x"}""")
        assertEquals(1, calls.size)
        assertEquals("read_file", calls[0].name)
    }

    // ── 停止定稿用的「调用起点行」标记 ──

    @Test
    fun `startMarker 对默认模板返回独占一行起点且不误伤正文`() {
        val re = CustomToolParser.startMarker(CustomToolParser.DEFAULT_TEMPLATE)
        assertTrue(re != null, "默认模板首行是独占的「这是调用」，应有起点标记")
        assertTrue(re!!.containsMatchIn("这是调用"))
        assertTrue(re.containsMatchIn("正文\n  这是调用  \nread_file"))
        // 只认独占一行：同一行还有别的内容、或出现在句子中间，都不算起点。
        assertFalse(re.containsMatchIn("这是调用 read_file"))
        assertFalse(re.containsMatchIn("这是一段说明，这是调用并不存在"))
    }

    @Test
    fun `startMarker 跟随自定义模板的起点行`() {
        val tpl = """
            # 自定义起点
            INVOKE
            NAME {{name}}
            ID {{id}}
            ARGS {{args}}
        """.trimIndent()
        assertTrue(CustomToolParser.isTemplate(tpl))
        val re = CustomToolParser.startMarker(tpl)
        assertTrue(re != null)
        assertTrue(re!!.containsMatchIn("随便正文\nINVOKE\nNAME read_f"))
        assertFalse(re.containsMatchIn("随便正文\n这是调用\nread_file"),
            "模板改了起点就不该再认内置标记")
    }

    @Test
    fun `startMarker 对没有可靠起点的模板返回 null`() {
        // 首行字面与占位符同行：没有独占的起点行，宁可残留半截协议也不误截正文
        val inline = "TOOL {{name}}\nID {{id}}\nARGS {{args}}"
        assertTrue(CustomToolParser.isTemplate(inline))
        assertNull(CustomToolParser.startMarker(inline))
        // 以占位符开头
        assertNull(CustomToolParser.startMarker("{{name}} | {{args}}"))
        // regex: 模式没有字面起点
        assertNull(CustomToolParser.startMarker("regex: (?m)^TOOL\\s+(\\S+)\\s+(\\{.*\\})"))
        // 空白 / 非法 / 旧档案自然语言说明
        assertNull(CustomToolParser.startMarker("   "))
        assertNull(CustomToolParser.startMarker("调用 {{name}}"))
        assertNull(CustomToolParser.startMarker("### 工具结果格式\n……"))
    }

    @Test
    fun `startMarker 拒绝过短与含空白的候选行`() {
        assertNull(CustomToolParser.startMarker("T\n{{name}}\n{{args}}"))
        assertNull(CustomToolParser.startMarker("TO CALL\n{{name}}\n{{args}}"))
    }
}
