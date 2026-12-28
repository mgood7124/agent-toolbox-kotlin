package com.mcp.deepseek

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `:llm` 的 **API 级别**契约。
 *
 * 本模块是 `com.android.library` 且 `minSdk = 24`，没有开 core library desugaring。
 * 于是「编译期能过、Android 7.x 运行期抛 `NoClassDefFoundError`」成了一个静默陷阱：
 * 编译器不报错，纯 JVM 单测也复现不出来（要么类存在、要么是 android.jar 的 stub）。
 *
 * 唯一能在 CI 里守住它的办法就是**读源码**。这里钉的是已经踩过的那个坑：
 * `java.util.Base64` 是 API 26 才有的类，而它在 [DeepSeekApi.buildPowHeader] 里——
 * 那是 completion 与 upload 求解 PoW 之后必经的一步，崩了就等于
 * 「Android 7.x 上所有对话请求失败」。
 *
 * 改回 `java.util.Base64` 的动机通常是「想在纯 JVM 单测里验证本方法」，
 * 但那样换来的可测性抵不过旧机型整体不可用；真要测编码结果，
 * 该测的是「不带换行」这个约束，而不是哪个实现类。
 */
class ApiLevelContractTest {

    private fun deepSeekApiSource(): String {
        // 单测的工作目录是模块根（:llm），但 IDE / 聚合任务下可能是仓库根，两条都试。
        val candidates = listOf(
            File("src/main/kotlin/com/mcp/deepseek/DeepSeekApi.kt"),
            File("llm/src/main/kotlin/com/mcp/deepseek/DeepSeekApi.kt"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: throw AssertionError(
                "找不到 DeepSeekApi.kt（试过 " + candidates.joinToString { it.absolutePath } + "）",
            )
        return file.readText().replace("\r\n", "\n")
    }

    @Test
    fun `PoW 头不得使用 API 26 才有的 java_util_Base64`() {
        val src = deepSeekApiSource()
        assertFalse(
            "java.util.Base64 是 API 26 才有的类，:llm 的 minSdk=24 —— " +
                "Android 7.x 上会在 buildPowHeader 处抛 NoClassDefFoundError，所有对话请求失败。",
            src.contains("import java.util.Base64"),
        )
        assertFalse(
            "不得直接引用 java.util.Base64 的编码器",
            src.contains("java.util.Base64."),
        )
    }

    @Test
    fun `PoW 头用 android util Base64 且不带换行`() {
        val src = deepSeekApiSource()
        assertTrue(
            "X-DS-PoW-Response 是 HTTP 头值，编码结果绝不能带换行（会被当成头结束），" +
                "所以必须显式 NO_WRAP。",
            src.contains("android.util.Base64.encodeToString"),
        )
        assertTrue(
            "NO_WRAP 与 java 的 getEncoder() 输出逐字节一致",
            src.contains("android.util.Base64.NO_WRAP"),
        )
    }
}
