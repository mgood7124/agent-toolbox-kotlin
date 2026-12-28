package com.mcp.toolbox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 同一根因不得重复报多条。
 *
 * 真实现场（call_4）：输出三条「第 N 行开始的字符串没有闭合」，
 * N = 3 / 5 / 7 —— 分别是外层对象、arguments、code 各自的 `{`。
 * 它们不平衡是同一个根因，报最外层一条就够。
 */
class DuplicateIssueTest {

    @Test
    fun unterminatedStringReportedOnce() {
        val text = """{
"name": "run_code",
"arguments": {
"code": "const x = 1;",
"description": "d"
""""
        val i = checkJsonProtocolSyntax(text)
        println("[DUP] issues=" + i.size + " -> " + i)
        assertEquals(1, i.size, "同一根因只报一条：" + i)
    }

    @Test
    fun unterminatedStringWithNestedObjects() {
        val text = """{
"name": "run_code",
"arguments": {
"code": {
"inner": [1, 2
""""
        val i = checkJsonProtocolSyntax(text)
        println("[DUP] nested=" + i.size + " -> " + i)
        assertTrue(i.size <= 1, "深层嵌套也只报一条：" + i)
    }
}
