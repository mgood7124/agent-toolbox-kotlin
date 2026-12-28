package com.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「重建向量」进度条按**条数**显示（源码契约）。
 *
 * ## 用户的原话
 *
 * 「重建的进度条数量显示 0/0，实际重建约 30 条了」。
 *
 * ## 根因
 *
 * [ProgressHandle.update] 是**字节**口径：内部用 human(v) 把参数格式化成 KB/MB。
 * 重建向量传的是**条数**（done=1..30），human(30) = "0 KB" → 界面显示 "0 KB / 0 KB"，
 * 看起来像进度完全没动。所以按条计的任务必须走 updateCount（显示 "3 / 30 条"）。
 *
 * ProgressHandle 依赖 Android View，纯 JVM 单测起不来，因此按仓库既有做法在源码层断言。
 */
class ProgressCountLabelTest {

    private val dialogsSrc: String by lazy { find("MaterialDialogs.kt") }
    private val memorySrc: String by lazy { find("MemoryManagementFragment.kt") }

    private fun find(name: String): String =
        listOf(
            "src/main/java/com/mcp/$name",
            "app/src/main/java/com/mcp/$name",
        ).map(::File).first { it.exists() }.readText()

    @Test
    fun `重建进度必须按条数更新而不是字节口径的 update`() {
        val start = memorySrc.indexOf("private fun rebuildVectors(")
        assertTrue("应能找到 rebuildVectors", start >= 0)
        val body = memorySrc.substring(start).take(1200)
        assertTrue("重建进度必须调 updateCount（传条数）", body.contains("handle.updateCount(done, total)"))
        assertFalse(
            "不能再用字节口径的 update 传条数 —— human(30)=\"0 KB\" 会显示成 0/0",
            body.contains("handle.update(done.toLong()"),
        )
    }

    @Test
    fun `updateCount 按条数显示且不经过 human 格式化`() {
        val start = dialogsSrc.indexOf("fun updateCount(done: Int, total: Int)")
        assertTrue("ProgressHandle 必须有 updateCount", start >= 0)
        val body = dialogsSrc.substring(start, minOf(dialogsSrc.length, start + 600))
        assertTrue("进度条要按 done/total 算百分比", body.contains("bar.progress = ((done.toLong() * 100) / total)"))
        assertTrue("文案要带「条」", body.contains("\" / \" + total + \" 条\""))
        assertFalse("条数不能走 human()（那是字节格式化）", body.contains("human("))
    }
}
