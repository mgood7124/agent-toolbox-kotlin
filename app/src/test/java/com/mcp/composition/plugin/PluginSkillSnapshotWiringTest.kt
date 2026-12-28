package com.mcp.composition.plugin

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「技能清单什么时候被刷新」的接线契约。
 *
 * 快照本身的行为在 [PluginSkillSnapshotTest] 里钉；这里钉的是**谁去调它**。
 * 这一层最容易静默退化：快照代码写得再对，只要某个入口忘了调，表现就是
 * 「插件里看到的技能清单永远停在第一次启用那一刻」，而且不报错、不抛异常，
 * 只有用户发现「我关了那个技能，插件怎么还说它可用」时才暴露。
 *
 * 沿用本仓库既有的做法（无 Robolectric，见 PluginSkillAutoEnableTest）：读源码做契约断言。
 * 断言的是**行为句**（调了哪个方法）而不是实现细节，所以重构方法体不会误伤。
 */
class PluginSkillSnapshotWiringTest {

    private fun read(rel: String): String = File(repoRoot(), rel).readText()

    private fun repoRoot(): File {
        var d = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (d.parentFile != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile!!
        return d
    }

    private val runtime by lazy { read("app/src/main/java/com/mcp/composition/ToolRuntime.kt") }

    private val manager by lazy { read("app/src/main/java/com/mcp/composition/plugin/PluginManager.kt") }

    /** 从某个函数头开始，按花括号配对截出函数体（与 PluginSkillAutoEnableTest 同一把尺子）。 */
    private fun bodyOf(text: String, header: String): String {
        val start = text.indexOf(header)
        assertTrue("找不到函数 $header（改名了就要同步改这条契约）", start >= 0)
        val body = StringBuilder()
        var depth = 0
        var seen = false
        for (ch in text.substring(start)) {
            body.append(ch)
            if (ch == '{') { depth++; seen = true } else if (ch == '}') {
                depth--
                if (seen && depth == 0) break
            }
        }
        return body.toString()
    }

    @Test
    fun `插件启用或停用后要刷新快照`() {
        // 插件启用 = 它第一次拿到清单；停用 = 不该再有「新鲜的」清单可读。
        val body = bodyOf(runtime, "internal fun publishPluginTopology(reason: String) {")
        assertTrue("publishPluginTopology 里没刷新快照", body.contains("publishSkillSnapshot(reason)"))
    }

    @Test
    fun `重扫插件后要刷新快照`() {
        // 新导入的插件走这条路，没经过 setPluginEnabled。
        val body = bodyOf(runtime, "fun rescanPlugins() {")
        assertTrue("rescanPlugins 里没刷新快照", body.contains("publishSkillSnapshot("))
    }

    @Test
    fun `重扫技能后要刷新快照`() {
        // 导入 / 删除技能、预设切换都走 rescanSkills：清单必然变了。
        val body = bodyOf(runtime, "fun rescanSkills() {")
        assertTrue("rescanSkills 里没刷新快照", body.contains("publishSkillSnapshot("))
    }

    @Test
    fun `冷启动也要写一次（用户没做任何动作时脚本也要能预检）`() {
        assertTrue(
            "组合根没在启动时写快照",
            runtime.contains("PluginSkillSnapshot.writeAll(") &&
                runtime.contains("启动时刷新技能快照失败"),
        )
    }

    @Test
    fun `快照只写给已启用的插件`() {
        // 写入入口只给 enabledRoots()：直接遍历 roots 会把快照写进禁用插件的目录。
        assertTrue("缺少 enabledRoots", manager.contains("fun enabledRoots(): List<File>"))
        val snapshotCall = bodyOf(runtime, "private fun publishSkillSnapshot(reason: String) {")
        assertTrue("写入必须锚定已启用插件", snapshotCall.contains("pluginManager.enabledRoots()"))
    }

    @Test
    fun `快照不能算进插件内容哈希`() {
        // generatedAt 每次都不同：算进去会让该插件被永久判成「已变化」，每次重扫都重新激活。
        val hash = bodyOf(manager, "private fun directoryHash(dir: File, pluginId: String): String {")
        assertTrue("directoryHash 没跳过 .cache", hash.contains("PluginSkillSnapshot.CACHE_DIR"))
    }
}
