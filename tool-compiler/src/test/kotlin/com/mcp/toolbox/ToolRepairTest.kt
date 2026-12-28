package com.mcp.toolbox

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 「聚焦修复」测试桩：证明工具调用被拒时回给模型的是**最小**纠错信息——
 * 出错字段（含类型/必填/多行写法）+ 正确签名 + 一条修正指令，
 * 而不是原来那句只含聚合错误串的 `invalid arguments for x: …`。
 */
class ToolRepairTest {

    private fun editTool(): ToolDef = tool("edit_file") {
        description = "编辑文件"
        string("path") { description = "文件路径" }
        string("old_string") { description = "被替换的原文"; multiLine = true }
        string("new_string") { description = "替换后的内容"; multiLine = true }
        boolean("replace_all") { description = "是否全部替换"; required = false }
    }

    @Test
    fun `缺少必填参数时给出字段说明与签名`() {
        val t = editTool()
        val problems = listOf("$: 缺少必填参数 \"old_string\"")
        val text = ToolRepair.invalidArguments("edit_file", t, problems)
        assertTrue(text.contains("invalid arguments for edit_file"), text)
        assertTrue(text.contains("缺少必填参数"), "原始错误串要保留，便于日志检索: $text")
        assertTrue(text.contains("old_string"), text)
        assertTrue(text.contains("必填"), "要标出必填: $text")
        assertTrue(text.contains("「数据」标签下的 JSON 对象"), "多行参数要提示写进「数据」标签的 JSON 对象: $text")
        assertTrue(text.contains("正确签名：edit_file("), text)
        assertTrue(text.contains("replace_all"), "签名要含可选参数: $text")
        assertTrue(text.contains("请只修正上述问题后重新调用 edit_file"), text)
    }

    @Test
    fun `类型错误时回显期望类型与相关参数`() {
        val t = editTool()
        val text = ToolRepair.invalidArguments("edit_file", t, listOf("$.path: 期望类型 string, 实际 integer"))
        assertTrue(text.contains("$.path: 期望类型 string, 实际 integer"), text)
        assertTrue(text.contains("- path (string，必填)"), text)
    }

    @Test
    fun `未知参数名时提示该工具没有这个参数`() {
        val t = editTool()
        val text = ToolRepair.invalidArguments("edit_file", t, listOf("$: 不允许多余参数 \"content\""))
        assertTrue(text.contains("content"), text)
        assertTrue(text.contains("该工具没有这个参数"), text)
    }

    @Test
    fun `工具名不存在时给出最接近候选`() {
        val text = ToolRepair.unknownTool("read_fil", listOf("read_file", "write_file", "run_bash"))
        assertTrue(text.contains("unknown tool: read_fil"), text)
        assertTrue(text.contains("最接近的候选：read_file"), text)
        assertTrue(text.contains("read_file, run_bash, write_file"), "可用清单应排序并完整列出: $text")
    }

    @Test
    fun `解析失败时给出原因、签名与格式要求`() {
        val text = ToolRepair.parseError(
            "edit_file",
            "「数据」段不是合法 JSON 对象",
            editTool()
        )
        assertTrue(text.contains("参数无法解析"), text)
        assertTrue(text.contains("「数据」段"), text)
        assertTrue(text.contains("正确签名：edit_file("), text)
        assertTrue(text.contains("「这是调用 / 轮次 / 数据 / 作用」"), text)
        assertTrue(!text.contains("<<<"), "LINE 档不再教定界块: $text")
    }

    @Test
    fun `签名渲染：必填加感叹号、参数统一指向数据标签 JSON 对象`() {
        assertEquals(
            "edit_file(path: string!, old_string: string!, new_string: string!, replace_all: boolean)" +
                "（参数写进「数据」标签下的一个 JSON 对象）",
            ToolRepair.signature(editTool())
        )
    }

    @Test
    fun `dispatch 失败返回聚焦修复 JSON`() = runBlocking {
        val box = Toolbox().apply { register(editTool()) }
        val out = box.dispatch("edit_file", """{"path":"/a.txt"}""")
        assertTrue(out.contains("\"error\""), out)
        assertTrue(out.contains("正确签名：edit_file("), out)
        assertTrue(out.contains("缺少必填参数"), out)
    }

@Test
        fun `JSON 协议签名不用定界块、用 JSON 骨架`() {
            val text = ToolRepair.invalidArguments(
                "edit_file", editTool(), listOf("$: 缺少必填参数 \"old_string\""), ToolProtocolStyle.JSON
            )
            assertTrue(text.contains("edit_file({\"path\": <string，必填>"), text)
            assertTrue(text.contains("<string，必填>"), "JSON 签名要标出类型与必填: $text")
            assertTrue(!text.contains("<<<"), "JSON 协议绝不能出现行式定界块: $text")
            assertTrue(!text.contains("冒号后写到行尾"), text)
        }
    
        @Test
        fun `JSON 协议下解析失败提示 arguments 是 JSON 对象`() {
            val text = ToolRepair.parseError("edit_file", "参数解析失败", editTool(), ToolProtocolStyle.JSON)
            assertTrue(text.contains("arguments 必须是合法 JSON 对象"), text)
            assertTrue(!text.contains("参数名 <<< 单独一行"), "JSON 协议不能教定界块: $text")
        }
    
        @Test
        fun `中文四行协议教数据标签 JSON 对象 不再教定界块`() {
            val text = ToolRepair.invalidArguments(
                "edit_file", editTool(), listOf("$: 缺少必填参数 \"old_string\""), ToolProtocolStyle.LINE
            )
            assertTrue(text.contains("「数据」标签下的 JSON 对象"), "LINE 档要教「数据」标签: $text")
            assertTrue(!text.contains("<<<"), "LINE 档不再教定界块: $text")
        }
    
    
    
        @Test
        fun `参数不属于本工具时允许改用别的工具`() {
            val text = ToolRepair.invalidArguments(
                "edit_file", editTool(), listOf("$: 不允许多余参数 \"description\"")
            )
            assertTrue(!text.contains("不要改用别的工具"), "选错工具时禁止换工具会把模型锁死: $text")
            assertTrue(text.contains("请先确认工具是否选对"), text)
        }
    
    
    
        @Test
        fun `嵌套字段错误回显完整路径而不是只回顶层`() {
            val t = tool("outer") {
                description = "外层"
                obj("options") {
                    description = "选项"
                    required = false
                    string("keyword") { description = "关键词" }
                }
            }
            val text = ToolRepair.invalidArguments("outer", t, listOf("$.options.keyword: 期望类型 string, 实际 integer"))
            assertTrue(text.contains("options.keyword"), "要回显完整路径: $text")
            assertTrue(text.contains("keyword"), text)
        }
    
    
    
        @Test
        fun `dispatchStyle 为 JSON 时修复文本不带定界块`() = runBlocking {
            val box = Toolbox().apply {
                register(editTool())
                dispatchStyle = ToolProtocolStyle.JSON
            }
            val out = box.dispatch("edit_file", """{"path":"/a.txt"}""")
            assertTrue(out.contains("缺少必填参数"), out)
            assertTrue(!out.contains("<<<"), "JSON 后端的修复文本不能出现行式定界块: $out")
        }

    // ── XML / DSML 方言 ────────────────────────────────────────────

    @Test
    fun `XML 协议签名教标签写法、不提定界块与冒号写法`() {
        val text = ToolRepair.invalidArguments(
            "edit_file", editTool(), listOf("$: 缺少必填参数 \"old_string\""), ToolProtocolStyle.XML
        )
        assertTrue(text.contains("parameter name=\"参数名\""), text)
        assertTrue(text.contains("多行内容直接写在标签之间"), text)
        assertTrue(!text.contains("<<<"), "XML 协议不能出现行式定界块: $text")
        assertTrue(!text.contains("冒号后写到行尾"), text)
    }

    @Test
    fun `XML 协议下解析失败提示标签写法`() {
        val text = ToolRepair.parseError("edit_file", "参数解析失败", editTool(), ToolProtocolStyle.XML)
        assertTrue(text.contains("parameter name=\"参数名\" 子标签"), text)
        assertTrue(text.contains("不要写成「参数名: 值」"), text)
        assertTrue(!text.contains("<<<"), "XML 档不再提旧行式定界块: $text")
    }

    @Test
    fun `dispatchStyle 为 XML 时修复文本走标签方言`() = runBlocking {
        val box = Toolbox().apply {
            register(editTool())
            dispatchStyle = ToolProtocolStyle.XML
        }
        val out = box.dispatch("edit_file", """{"path":"/a.txt"}""")
        assertTrue(out.contains("缺少必填参数"), out)
        assertTrue(!out.contains("<<<"), "XML 会话的修复文本不能出现行式定界块: $out")
    }

    // ── 原生 function calling 方言 ──────────────────────────────────

    @Test
    fun `function calling 方言的回执不含行式定界块与冒号写法`() {
        val text = ToolRepair.invalidArguments(
            "edit_file", editTool(), listOf("$: 缺少必填参数 \"old_string\""), ToolProtocolStyle.FUNCTION_CALLING
        )
        assertTrue(!text.contains("<<<"), "原生 FC 后端不能出现行式定界块: $text")
        assertTrue(!text.contains("冒号后写到行尾"), "原生 FC 后端不能出现行式值写法: $text")
        assertTrue(text.contains("换行用"), "要说明多行值怎么写: $text")
    }

    @Test
    fun `function calling 的签名不带 name-arguments 信封`() {
        val text = ToolRepair.invalidArguments(
            "edit_file", editTool(), listOf("$: 缺少必填参数 \"old_string\""), ToolProtocolStyle.FUNCTION_CALLING
        )
        assertTrue(text.contains("正确签名：edit_file(path: string!"), "应是函数签名形态: $text")
        assertTrue(!text.contains("{\"path\""), "原生 FC 没有 name/arguments 信封: $text")
    }

    @Test
    fun `function calling 的解析失败提示指向重新发起 function call`() {
        val text = ToolRepair.parseError("edit_file", "参数解析失败", editTool(), ToolProtocolStyle.FUNCTION_CALLING)
        assertTrue(text.contains("按上述签名重新调用"), text)
        assertTrue(!text.contains("定界块"), "原生 FC 后端不能出现行式定界块: $text")
    }

    @Test
    fun `dispatchStyleProvider 优先于快照字段`() = runBlocking {
        val box = Toolbox().apply {
            register(editTool())
            dispatchStyle = ToolProtocolStyle.LINE
            dispatchStyleProvider = { ToolProtocolStyle.FUNCTION_CALLING }
        }
        val out = box.dispatch("edit_file", """{"path":"/a.txt"}""")
        assertTrue(out.contains("缺少必填参数"), out)
        assertTrue(!out.contains("<<<"), "解析器给出的方言应覆盖快照字段: $out")
    }

    @Test
    fun `dispatchOrThrow 失败抛出聚焦修复消息`() = runBlocking {
        val box = Toolbox().apply { register(editTool()) }
        val e = assertFailsWith<ToolCallException> { box.dispatchOrThrow("edit_file", """{"path":"/a.txt"}""") }
        assertEquals("edit_file", e.toolName)
        assertTrue(e.message!!.contains("正确签名：edit_file("), e.message!!)
        val unknown = assertFailsWith<ToolCallException> { box.dispatchOrThrow("nope", "{}") }
        assertTrue(unknown.message!!.contains("unknown tool"), unknown.message!!)
    }
}
