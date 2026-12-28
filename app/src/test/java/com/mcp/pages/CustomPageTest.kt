package com.mcp.pages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule
import java.io.File

/**
 * 自定义页面数据层的契约。
 *
 * 用户会直接在文件管理器里建目录、改 json、删文件，所以这一层最重要的性质是
 * **不抛异常、不越界**：坏目录跳过、entry 不能跑出目录、id 不能是路径片段。
 */
class CustomPageTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `id 只允许安全字符`() {
        assertTrue(CustomPage.isValidId("my-page_1"))
        assertFalse(CustomPage.isValidId("../evil"))
        assertFalse(CustomPage.isValidId("a/b"))
        assertFalse(CustomPage.isValidId(".hidden"))
        assertFalse(CustomPage.isValidId(""))
        assertFalse(CustomPage.isValidId("x".repeat(49)))
    }

    @Test
    fun `目录里没有 index_html 时不算有效页面`() {
        val dir = tmp.newFolder("empty-page")
        assertNull(CustomPage.load(dir))
    }

    @Test
    fun `缺 page_json 时用目录名当标题`() {
        val dir = tmp.newFolder("bare")
        File(dir, "index.html").writeText("<html></html>")
        val page = CustomPage.load(dir)
        assertTrue(page != null)
        assertEquals("bare", page!!.title)
        assertTrue(page.visible)
    }

    @Test
    fun `page_json 可改标题与入口文件`() {
        val dir = tmp.newFolder("custom")
        File(dir, "index.html").writeText("<html></html>")
        File(dir, "app.html").writeText("<html></html>")
        File(dir, "page.json").writeText(
            """{"title":"仪表盘","description":"看余额","entry":"app.html","visible":false}"""
        )
        val page = CustomPage.load(dir)!!
        assertEquals("仪表盘", page.title)
        assertEquals("看余额", page.description)
        assertEquals("app.html", page.entry)
        assertFalse(page.visible)
    }

    @Test
    fun `entry 含路径穿越时回退到默认入口`() {
        val dir = tmp.newFolder("traversal")
        File(dir, "index.html").writeText("<html></html>")
        File(dir, "page.json").writeText("""{"entry":"../../secret.html"}""")
        val page = CustomPage.load(dir)
        // 默认入口存在 → 页面仍可用，但 entry 必须是 index.html
        assertTrue(page != null)
        assertEquals(CustomPage.DEFAULT_ENTRY, page!!.entry)
    }

    @Test
    fun `page_json 写坏时不抛异常`() {
        val dir = tmp.newFolder("broken-json")
        File(dir, "index.html").writeText("<html></html>")
        File(dir, "page.json").writeText("{ 这不是 json")
        val page = CustomPage.load(dir)
        assertTrue("坏 json 应退回默认值而不是让页面消失", page != null)
        assertEquals("broken-json", page!!.title)
    }

    @Test
    fun `模板 html 自带 AppBridge 示例与视口声明`() {
        val html = CustomPage.templateHtml("演示")
        assertTrue("必须声明 viewport（否则手机上排版错乱）", html.contains("name=\"viewport\""))
        assertTrue("必须演示 AppBridge", html.contains("window.AppBridge"))
        assertTrue("标题要注入", html.contains("演示"))
        assertTrue("必须是完整 html", html.contains("</html>"))
    }

    @Test
    fun `模板 meta 可被解析回一份声明`() {
        val meta = CustomPage.templateMeta("我的页面")
        assertTrue(meta.contains("\"title\""))
        assertTrue(meta.contains("我的页面"))
        assertTrue(meta.contains("index.html"))
    }
}
