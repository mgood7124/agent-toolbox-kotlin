package com.mcp.composition

import com.mcp.core.prompt.PromptSeams
import com.mcp.core.service.ServiceKey
import com.mcp.core.service.Services
import com.mcp.llm.LlmSeams
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 五路 provider 收编后的**键表 ↔ 组合根**契约。
 *
 * 不在这里调 [ServiceWiring.ensureRegistered]：它需要 Android Context，本地 JVM 单测拿不到；
 * 真正防止「加第 6 个键却忘注册」的是启动时的 [Services.verify]。这里锁住另外两件可静态验证的事：
 * 键名没有重复、每个键都属于唯一的模块键表。重复名字会让类型不同的 provider 在运行期撞车。
 */
class ServiceWiringKeysTest {
    private val disposers = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        disposers.asReversed().forEach { it() }
    }

    @Test
    fun providerKeys_haveUniqueStableNames() {
        val keys = PromptSeams.All + LlmSeams.All
        // 7 = 3 个 prompt 键 + 4 个 llm 键（新增 llm.pluginClient：插件接管模型通道）。
        assertEquals(7, keys.size)
        assertEquals(keys.size, keys.map { it.name }.toSet().size)
        assertEquals(
            listOf(
                "prompt.mcpContext", "prompt.memoryIndex", "prompt.memoryAvailable",
                "llm.litertClient", "llm.mnnClient", "llm.webAutomationDriver",
                "llm.pluginClient",
            ),
            keys.map { it.name },
        )
    }

    @Test
    fun providerIsReadAtUseTime_notAssemblyTime() {
        // 不能「注册时算一个字符串」：会话中途写入的记忆必须立刻出现在下一次取数里。
        var memory = "first"
        disposers += Services.provide(PromptSeams.MemoryIndex) { memory }
        assertEquals("first", Services.get(PromptSeams.MemoryIndex)?.invoke())
        memory = "second"
        assertEquals("second", Services.get(PromptSeams.MemoryIndex)?.invoke())
    }

    @Test
    fun missingRequiredKey_failsWithItsName() {
        val key = ServiceKey<() -> String>("test.serviceWiring.missing")
        val error = runCatching { Services.verify(listOf(key)) }.exceptionOrNull()
        assertNotNull("框架没接上不能靠 Noop 静默吞掉", error)
        assertTrue(error!!.message.orEmpty().contains(key.name))
    }
}
