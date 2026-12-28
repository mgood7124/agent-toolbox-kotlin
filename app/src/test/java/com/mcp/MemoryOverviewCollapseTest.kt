package com.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 记忆页顶部概览「可折叠」的结构契约（防回归）。
 *
 * 这一版最容易踩的不是动画，而是 **AppBarLayout 的测量规则**：
 * `getTotalScrollRange()` 从第 0 个子 View 开始累加带 SCROLL flag 的子 View，
 * 遇到第一个不带 SCROLL 的就 `break`。所以一旦有人把 Toolbar 挪回 AppBarLayout 里、
 * 或者把概览换成第二项，滚动范围会静默变成 0 —— 界面照常显示，只是「怎么划都折不起来」，
 * 没有任何异常日志。用源码/布局断言把这个顺序钉死。
 */
class MemoryOverviewCollapseTest {

    private fun resFile(rel: String): File {
        val candidates = listOf(File("src/main/res/$rel"), File("../app/src/main/res/$rel"))
        return candidates.firstOrNull { it.exists() }
            ?: error("找不到资源 $rel（尝试过: ${candidates.joinToString { it.path }}）")
    }

    private val root: Element by lazy {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        factory.newDocumentBuilder().parse(resFile("layout/fragment_memory_management.xml")).documentElement
    }

    private fun Element.children(): List<Element> =
        (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>()

    private fun Element.byId(id: String): Element? {
        if (idAttr() == id) return this
        for (c in children()) c.byId(id)?.let { return it }
        return null
    }

    private fun Element.attr(name: String): String? {
        val androidNs = "http://schemas.android.com/apk/res/android"
        val autoNs = "http://schemas.android.com/apk/res-auto"
        if (hasAttributeNS(androidNs, name)) return getAttributeNS(androidNs, name)
        if (hasAttributeNS(autoNs, name)) return getAttributeNS(autoNs, name)
        if (hasAttribute(name)) return getAttribute(name)
        return null
    }

    private fun Element.idAttr(): String? =
        attr("id")?.removePrefix("@+id/")?.removePrefix("@id/")

    @Test
    fun `概览必须是 AppBarLayout 的第一个子 View 且带 scroll`() {
        val appBar = root.byId("memoryAppBar") ?: error("布局里找不到 memoryAppBar")
        val first = appBar.children().firstOrNull()
        assertEquals(
            "AppBarLayout 的第一个子 View 必须是可折叠概览：getTotalScrollRange 从头累加，" +
                "在它前面插任何不带 scroll 的 View（例如 Toolbar）都会让滚动范围算成 0",
            "memoryOverview",
            first?.idAttr(),
        )
        assertTrue(
            "概览必须带 scroll flag（scroll|enterAlways|snap），否则列表滚动不会带动它",
            first?.attr("layout_scrollFlags")?.split("|")?.contains("scroll") == true,
        )
    }

    @Test
    fun `Toolbar 不在 AppBarLayout 内`() {
        val appBar = root.byId("memoryAppBar") ?: error("布局里找不到 memoryAppBar")
        assertNull(
            "Toolbar 放进 AppBarLayout 会挡在概览前面，使折叠范围变 0（见类注释）",
            appBar.byId("memoryToolbar"),
        )
        assertTrue("Toolbar 应该留在外层，作为固定顶栏", root.byId("memoryToolbar") != null)
    }

    @Test
    fun `立即回忆在动作行最右侧`() {
        val btn = root.byId("btnRecallNow") ?: error("布局里找不到 btnRecallNow")
        val row = btn.parentNode as? Element ?: error("btnRecallNow 没有父节点")
        val siblings = row.children()
        assertEquals(
            "「立即回忆」是该块唯一的高频主操作，必须在动作行最右（拇指自然落点）",
            "btnRecallNow",
            siblings.lastOrNull()?.idAttr(),
        )
        val spacer = siblings.dropLast(1).lastOrNull()
        assertEquals(
            "用 Space(weight=1) 把主按钮顶到右侧，而不是给整行加 gravity",
            "Space",
            spacer?.tagName?.substringAfterLast('.'),
        )
        assertEquals("Space 必须吃掉剩余宽度", "1", spacer?.attr("layout_weight"))
    }
}
