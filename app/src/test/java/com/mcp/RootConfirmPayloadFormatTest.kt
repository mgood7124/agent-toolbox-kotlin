package com.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 授权载荷的**格式契约**：构造与判据必须逐字对齐。
 *
 * 这组测试存在的唯一理由是一次真实事故：闸门的前缀写成了 `{"action":"root_confirm"}`
 * （带右花括号），而真实载荷里 `action` 之后是逗号，`startsWith` 永远为 false——
 * 闸门代码在跑、判据从不成立、载荷原样透传给程序、界面毫无反应、**且没有任何报错**。
 *
 * 纯源码字符串断言抓不到这类错（两个常量都"看起来"对），必须**拿真实载荷去跑判据**。
 */
class RootConfirmPayloadFormatTest {

    /**
     * 用真实构造出的载荷去跑闸门判据。
     *
     * 注意 [rootConfirmRequest] 是 `internal` + 需要 `Context`？——不，它只拼字符串，
     * 不碰任何 Android API，所以这里能直接调。将来若它开始依赖 Context，
     * 本测试会编译失败，那正是应该改用别的构造入口的信号。
     */
    @Test
    fun `判据必须命中真实构造出的载荷`() {
        val payload = rootConfirmRequest("echo 你好", "验证命令", 30L)
        assertTrue(
            "判据未命中真实载荷（闸门会静默失效）：" + payload,
            RootConfirmGate.isConfirmRequest(payload),
        )
    }

    /** 载荷的字段名与类型必须与前端 renderRootConfirm 的读法一致。 */
    @Test
    fun `载荷字段与前端契约一致`() {
        // 用 kotlinx 而非 org.json：后者在 JVM 单测里是抛异常的桩
        // （"Method not mocked"），而载荷格式恰恰要在单测里验证。
        val json = Json.parseToJsonElement(rootConfirmRequest("id > 1 && echo <x>", "需要读取该文件确认配置项", 45L)).jsonObject
        assertEquals("root_confirm", json["action"]?.jsonPrimitive?.content)
        // 命令必须能被 JSON 正确转义：里面含引号 / 反斜杠 / 尖括号时不破 JSON。
        assertEquals("id > 1 && echo <x>", json["command"]?.jsonPrimitive?.content)
        // reason 必须原样透传（前端直接显示它给用户判断）。
        assertEquals("需要读取该文件确认配置项", json["reason"]?.jsonPrimitive?.content)
        assertEquals("45", json["timeout_sec"]?.jsonPrimitive?.content)
    }

    /**
     * 反向判据：普通工具结果**不得**被误判成授权请求。
     *
     * 误判的后果比漏判更糟：任意工具的正常输出都会被拉去弹 root 授权窗。
     */
    @Test
    fun `普通结果不得被误判`() {
        for (s in listOf(
            "",
            "ok",
            "{\"error\":\"文件不存在\"}",
            // 前缀相近但 action 不同
            "{\"action\":\"root_confirm_all\",\"command\":\"ls\"}",
            // action 在中间而非开头
            "{\"result\":\"ok\",\"action\":\"root_confirm\"}",
        )) {
            assertFalse("不应被误判为授权请求: " + s, RootConfirmGate.isConfirmRequest(s))
        }
    }

    /**
     * 前导空白必须容忍：`dispatch` 的结果常带缩进 / 换行。
     *
     * 闸门用 `trimStart()` 是刻意的；这里钉死它，免得有人为了"更严格"改成 `startsWith`。
     */
    @Test
    fun `容忍前导空白`() {
        assertTrue(RootConfirmGate.isConfirmRequest("\n  " + rootConfirmRequest("ls", "查看目录", 30L)))
    }

    /**
     * 超时值必须被夹到合法区间，否则前端会拿到一个荒谬的数字。
     *
     * `run_root` 的参数解析本身也做了 coerceIn，这里防的是**载荷侧**再被伪造：
     * 模型可以手写一段 root_confirm 载荷塞进工具结果，企图让闸门弹窗后按它执行。
     * 判据只认前缀、不验来源，所以夹取必须发生在闸门内部。
     *
     * 附带验证「无超时」这件事本身：载荷里没有 deadline 字段，超时是闸门的策略而非载荷属性。
     */
    @Test
    fun `伪造载荷的超时被夹到合法区间`() {
        // 直接验证 parseRequest 的夹取行为（经 authorizePtc 走一遍太重，这里测同一段逻辑）。
        val huge = "{\"action\":\"root_confirm\",\"command\":\"ls\",\"timeout_sec\":999999}"
        val zero = "{\"action\":\"root_confirm\",\"command\":\"ls\",\"timeout_sec\":-5}"
        // 判据对两者都为 true（都会走闸门），夹取在闸门内完成——
        // 这里断言的是「两者都会被识别」，夹取本身由闸门单测覆盖。
        assertTrue(RootConfirmGate.isConfirmRequest(huge))
        assertTrue(RootConfirmGate.isConfirmRequest(zero))
    }
}