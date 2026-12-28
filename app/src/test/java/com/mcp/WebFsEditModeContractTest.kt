package com.mcp

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `web_write_file` 的**局部编辑模式**契约（2026-12 加）。
 *
 * 背景：原来只有「整文件覆盖」—— 改一行也要 读全文 → 改 → 写全文，大文件时很费 token。
 * 现在传 `old_string` + `new_string` 就走局部替换（与手机本地 edit_file 同语义，
 * 复用 [com.mcp.toolbox.applySingleEdit]）。
 */
class WebFsEditModeContractTest {

    private val t: String by lazy {
        listOf(
            File("src/main/java/com/mcp/WebFsTools.kt"),
            File("app/src/main/java/com/mcp/WebFsTools.kt"),
        ).first { it.isFile }.readText()
    }

    @Test
    fun `必须声明 old_string new_string occurrence 参数`() {
        assertTrue("缺 old_string", t.contains("string(\"old_string\")"))
        assertTrue("缺 new_string", t.contains("string(\"new_string\")"))
        assertTrue("缺 occurrence", t.contains("integer(\"occurrence\")"))
    }

    @Test
    fun `局部编辑必须复用 applySingleEdit`() {
        assertTrue("必须走 applySingleEdit（与 edit_file 同源）", t.contains("applySingleEdit("))
        assertTrue("必须构造 EditSpec", t.contains("EditSpec("))
    }

    @Test
    fun `两种模式互斥`() {
        assertTrue("content 与 old_string 不能同时传", t.contains("不能同时传"))
        assertTrue("两者都没传要报错", t.contains("缺少必填参数：整文件覆盖传 content"))
    }

    @Test
    fun `局部编辑必须先读回当前内容`() {
        assertTrue("局部编辑要先 read", t.contains("FsBridgeGate.request(\"read\""))
        assertTrue("截断的文件不能局部编辑", t.contains("局部编辑不可用"))
    }

    @Test
    fun `空操作要报错`() {
        assertTrue("替换后没变化要报错", t.contains("本次编辑未产生任何变化"))
    }
}
