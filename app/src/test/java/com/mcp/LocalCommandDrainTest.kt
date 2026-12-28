package com.mcp

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「本地斜杠命令不得被当成用户提问发出」的契约。
 *
 * 回归背景：前端旧顺序是 `if (busy) { 入队 }` 在命令分派之前，于是生成中打的
 * `/goal`、`/compress`、`/system` 全被排进队列；而 native 的 drainNextTurn
 * 出队后直接调 innerSendMessage，**不认识斜杠命令** —— 模型收到字面量 "/goal 修 bug"。
 *
 * 修法两条：前端把命令提到 busy 之前；native 出队时按白名单执行命令。
 * 这条测试钉 native 那一半 —— 它一旦退回旧写法，这里立刻红。
 */
class LocalCommandDrainTest {

    private fun bridgeSource(): String {
        val rel = "src/main/java/com/mcp/ChatBridge.kt"
        val f = listOf(File(rel), File("app/$rel")).firstOrNull { it.isFile }
        assertTrue("找不到 ChatBridge.kt（workingDir=" + File(".").absolutePath + "）", f != null)
        return f!!.readText()
    }

    private fun drainBody(src: String): String {
        val head = src.indexOf("private fun drainNextTurn(sid: String) {")
        assertTrue("找不到 drainNextTurn", head >= 0)
        var d = 0
        var i = src.indexOf("{", head)
        val start = i
        while (i < src.length) {
            if (src[i] == '{') d++
            if (src[i] == '}') {
                d--
                if (d == 0) return src.substring(start, i + 1)
            }
            i++
        }
        return ""
    }

    @Test
    fun `出队后必须先判断是不是本地命令`() {
        val body = drainBody(bridgeSource())
        assertTrue("drainNextTurn 的函数体没截到，断言会假绿", body.isNotEmpty())
        assertTrue("出队后必须调 runDequeuedLocalCommand", body.contains("runDequeuedLocalCommand("))
        // 命令判断必须早于真正发送：否则命令已经作为提问发出去了
        val iCmd = body.indexOf("runDequeuedLocalCommand(")
        val iSend = body.indexOf("innerSendMessage(")
        assertTrue("应有 innerSendMessage 调用", iSend >= 0)
        assertTrue("命令判断必须排在 innerSendMessage 之前", iCmd in 0 until iSend)
    }

    @Test
    fun `命令白名单是白名单而不是前缀匹配`() {
        val src = bridgeSource()
        assertTrue("要有白名单常量", src.contains("LOCAL_COMMANDS"))
        // 必须是集合成员判断：前缀匹配会把 /goalx、/skill 这类误伤
        assertTrue("必须用集合成员判断", src.contains("head !in LOCAL_COMMANDS"))
        // /skill 会真的发请求，不该进白名单
        val decl = Regex("LOCAL_COMMANDS = setOf\\(([^)]*)\\)").find(src)?.groupValues?.get(1) ?: ""
        assertTrue("白名单应含 /goal", decl.contains("/goal"))
        assertTrue("白名单应含 /compress", decl.contains("/compress"))
        assertTrue("白名单应含 /system", decl.contains("/system"))
        assertTrue("/skill 会发请求，不该进白名单", !decl.contains("/skill"))
    }
}
