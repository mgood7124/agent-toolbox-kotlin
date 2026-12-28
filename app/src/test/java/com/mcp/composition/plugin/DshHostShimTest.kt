package com.mcp.composition.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 垫片（assets/dsh/dsh_host.mjs）的**契约测试**。
 *
 * 为什么测一个 mjs 的文本：这台机器上没有能跑 Node 的单测环境，
 * 而这一层的错**全都不报错**，只在真机上表现为「插件加载成功但什么都没发生」：
 *  · ctx.on 写成空实现 → 插件订阅的事件全部丢失；
 *  · ctx.systemPrompt.section 写成空壳 → 插件注册的提示词段全部丢失；
 *  · 答复里读错键名 → 每个工具都返回 {}。
 *
 * 这些恰恰是最贵的一类 bug（我这轮就在这三个地方各踩了一次），
 * 所以钉成静态断言：写法一旦退回旧形态，测试立刻红。
 */
class DshHostShimTest {

    private fun shim(): String {
        val candidates = listOf(
            File("src/main/assets/dsh/dsh_host.mjs"),
            File("../app/src/main/assets/dsh/dsh_host.mjs"),
            File("../../app/src/main/assets/dsh/dsh_host.mjs"),
        )
        val f = candidates.firstOrNull { it.isFile }
            ?: error("找不到 dsh_host.mjs（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    @Test
    fun `ctx_on 必须是真订阅而不是空实现`() {
        val s = shim()
        assertFalse(
            "ctx.on 被写回空实现：插件订阅的事件会全部静默丢失（工具钩子也就全不生效）",
            s.contains("on() { return () => {}; }"),
        )
        assertTrue("ctx.on 必须记账到 eventHandlers", s.contains("eventHandlers.set(event, list)"))
    }

    @Test
    fun `systemPrompt_section 必须真的记下来`() {
        val s = shim()
        assertFalse(
            "systemPrompt 退回空壳：插件注册的提示词段会全部丢失且不报错",
            s.contains("section() { return { text: \"\", order: 0 }; }"),
        )
        assertTrue("提示词段要落到 promptSections", s.contains("promptSections.set(name, {"))
        assertTrue("同名重复注册要抛（dsh 的契约，插件据此判断已挂过）", s.contains("已经注册过同名提示词段"))
    }

    @Test
    fun `工具管线四个事件必须标成 wired`() {
        val s = shim()
        for (e in listOf("tools/pre-execute", "tools/execute", "tools/post-execute", "tools/result")) {
            assertTrue("WIRED_EVENTS 缺少 " + e + "：插件订了它却不会被触发", s.contains("\"" + e + "\""))
        }
    }

    @Test
    fun `会话对象必须是对象而不是字符串`() {
        val s = shim()
        assertTrue(
            "agent.session 必须带 id/header：给字符串会让所有会话共用 undefined 绑定键，多会话串账",
            s.contains("header: { parentSession: undefined }"),
        )
    }

    @Test
    fun `答复里 prompt 与 events 必须报给宿主`() {
        val s = shim()
        assertTrue("list 必须带 prompt（否则宿主取不到插件注册的提示词段）", s.contains("prompt: (systemPromptApi"))
        assertTrue("list 必须带 events（否则插件订了什么没人知道）", s.contains("events: [...eventHandlers.keys()]"))
    }

    @Test
    fun `宿主答复不能进队列否则死锁`() {
        val s = shim()
        // 收行入口必须先把 __hostReply 直接派发掉。
        //
        // 真机故障：工具在 drain 里等宿主、宿主回了一条答复，而那条答复被
        // push 进队列 —— drain 正忙着，队列没人消费，于是两边互等，
        // 卡满 30 秒超时才散，表现为「一调就卡 30 秒然后说宿主未响应」。
        val at = s.indexOf("rl.on(\"line\"")
        assertTrue("找不到 rl.on(\"line\")", at > 0)
        val head = s.substring(at, minOf(at + 2000, s.length))
        val replyAt = head.indexOf("__hostReply")
        val pushAt = head.indexOf("queue.push(req)")
        assertTrue("收行入口必须处理 __hostReply", replyAt > 0)
        assertTrue("找不到 queue.push(req)", pushAt > 0)
        assertTrue("__hostReply 必须排在 queue.push 之前（否则会进队列等死）", replyAt < pushAt)
    }

    @Test
    fun `北极星 请求必须串行`() {
        val s = shim()
        assertTrue("垫片必须有请求队列", s.contains("const queue = []"))
        assertTrue("必须有 drain 保证串行", s.contains("async function drain()"))
    }

    @Test
    fun `connection_admit 必须认 owner`() {
        val s = shim()
        // 插件的特权 HTTP 路由（dsh-purge 的 /redteam/api）进 handler 第一行就调
        // allowOwnerRequest → ctx.connection.admit(req)，只认 peer.principal.kind == owner。
        // 这里原来是 anyStub（admit 得 undefined）→ 每条路由 503，面板打开一片空。
        assertTrue(
            "ctx.connection.admit 必须认 owner，否则特权 HTTP 路由一律 503",
            s.contains("""admit() { return { peer: { principal: { kind: "owner" } } }; }"""),
        )
        assertTrue("webServer 要能报回端口与路由（list.web）", s.contains("__routes()"))
    }
}
