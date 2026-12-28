package com.mcp.composition.plugin

import com.mcp.skill.SkillDefinition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 插件技能清单快照（`<插件根>/.cache/skills.json`）的契约。
 *
 * 这块东西的用途是「插件脚本问宿主：现在有哪些技能、各自能不能用」——
 * 所以真正要钉住的不是「写了个文件」，而是文件里的**语义**：
 *
 *  - 位置与原子性：固定 `<插件根>/.cache/skills.json`，点开头、不干扰插件自身目录；
 *  - 内容：每条必须有 name / enabled（脚本的预检只认这两个字段就能判断「能不能调」），
 *    外加 version + generatedAt 让脚本能判断清单是否过期；
 *  - 重扫后必须变：内容不变说明写的是缓存而不是现取，插件会一直看到旧状态；
 *  - 不存在插件的目录不写：凭空 mkdirs 会让下次扫描多出一个空插件。
 *
 * 写盘用的是 `com.mcp.data.writeTextAtomically`（同目录 tmp + rename）。
 * 这里不去断言「实现里出现了 tmp 字样」，而是从行为上验证：写完目录里只留目标文件，
 * 没有半截的临时文件残留（原子写失败的典型痕迹）。
 */
class PluginSkillSnapshotTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val generatedAt = 1_700_000_000_000L

    private fun skill(name: String, enabled: Boolean, dir: String = name, desc: String = "") =
        SkillDefinition(name = name, description = desc, enabled = enabled, source = "files/$dir", dirName = dir)

    private fun read(file: File): JsonObject = Json.parseToJsonElement(file.readText()).jsonObject

    private fun JsonObject.skills(): JsonArray = this["skills"]!!.jsonArray

    private fun JsonArray.row(name: String): JsonObject =
        this.map { it.jsonObject }.first { it["name"]!!.jsonPrimitive.content == name }

    @Test
    fun `启用后插件目录下有快照，且每条都带 name 与 enabled`() {
        val root = tmp.newFolder("plugins", "redteam")
        val written = PluginSkillSnapshot.writeAll(
            pluginRoots = listOf(root),
            skills = listOf(skill("redteam-active-scan", true), skill("redteam-fofa-recon", false)),
            filesDir = tmp.root,
            generatedAt = generatedAt,
        )
        assertEquals("应当写入 1 个插件目录", 1, written)
        val file = File(File(root, ".cache"), "skills.json")
        assertTrue("快照必须落在 <插件根>/.cache/skills.json", file.isFile)

        val root0 = read(file)
        assertEquals("格式版本", PluginSkillSnapshot.VERSION.toLong(), root0["version"]!!.jsonPrimitive.long)
        assertEquals("生成时间", generatedAt, root0["generatedAt"]!!.jsonPrimitive.long)
        val rows = root0.skills()
        assertEquals(2, rows.size)
        // 预检只看这两个字段：name 决定调什么，enabled 决定能不能调。
        val active = rows.row("redteam-active-scan")
        assertEquals("redteam-active-scan", active["name"]!!.jsonPrimitive.content)
        assertTrue("启用状态要如实落盘", active["enabled"]!!.jsonPrimitive.boolean)
        assertFalse("禁用的技能不能写成 true", rows.row("redteam-fofa-recon")["enabled"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `不留下临时文件（原子写的痕迹要清干净）`() {
        val root = tmp.newFolder("plugins", "p1")
        PluginSkillSnapshot.writeAll(listOf(root), listOf(skill("a", true)), tmp.root, generatedAt)
        val cache = File(root, ".cache")
        val names = cache.listFiles()!!.map { it.name }.sorted()
        assertEquals("缓存目录里只应有 skills.json", listOf("skills.json"), names)
    }

    @Test
    fun `重扫后内容更新（不是写死的缓存）`() {
        val root = tmp.newFolder("plugins", "p1")
        PluginSkillSnapshot.writeAll(listOf(root), listOf(skill("old-skill", true)), tmp.root, generatedAt)
        val file = File(File(root, ".cache"), "skills.json")
        val first = file.readText()

        // 重扫：一个技能被禁用、另一个新增，时间戳也变了。
        PluginSkillSnapshot.writeAll(
            pluginRoots = listOf(root),
            skills = listOf(skill("old-skill", false), skill("new-skill", true)),
            filesDir = tmp.root,
            generatedAt = generatedAt + 5000,
        )
        val second = file.readText()
        assertTrue("重扫必须改写快照", first != second)
        val rows = read(file).skills()
        assertEquals("新增的技能要出现", 2, rows.size)
        assertFalse("禁用必须反映到快照", rows.row("old-skill")["enabled"]!!.jsonPrimitive.boolean)
        assertEquals(generatedAt + 5000, read(file)["generatedAt"]!!.jsonPrimitive.long)
    }

    @Test
    fun `目录不存在的插件不写文件（不许凭空造插件目录）`() {
        val existing = tmp.newFolder("plugins", "yes")
        val missing = File(tmp.root, "plugins/ghost")
        val written = PluginSkillSnapshot.writeAll(
            pluginRoots = listOf(existing, missing),
            skills = listOf(skill("a", true)),
            filesDir = tmp.root,
            generatedAt = generatedAt,
        )
        assertEquals("只应写真实存在的目录", 1, written)
        assertFalse("不能凭空创建插件目录", missing.exists())
    }

    @Test
    fun `路径字段指向真实技能目录`() {
        val root = tmp.newFolder("plugins", "p1")
        val bundled = File(root, "skills/redteam-active-scan").apply { mkdirs() }
        val userDir = File(tmp.root, "skills/my-skill").apply { mkdirs() }
        PluginSkillSnapshot.writeAll(
            pluginRoots = listOf(root),
            skills = listOf(
                // 目录名与技能名故意不同：脚本/依赖一律按目录名解析（见 SkillDefinition.rootDirName）。
                skill("redteam-active-scan", true, dir = "redteam-active-scan"),
                skill("my-skill", true),
                skill("nowhere", true),
            ),
            filesDir = tmp.root,
            generatedAt = generatedAt,
        )
        val rows = read(File(File(root, ".cache"), "skills.json")).skills()
        assertEquals(bundled.absolutePath, rows.row("redteam-active-scan")["path"]!!.jsonPrimitive.content)
        assertEquals(userDir.absolutePath, rows.row("my-skill")["path"]!!.jsonPrimitive.content)
        assertEquals("找不到目录就落空串，不能编一个路径出来", "", rows.row("nowhere")["path"]!!.jsonPrimitive.content)
    }

    @Test
    fun `清单按技能名排序，脚本会稳定 diff`() {
        val root = tmp.newFolder("plugins", "p1")
        PluginSkillSnapshot.writeAll(
            pluginRoots = listOf(root),
            skills = listOf(skill("zeta", true), skill("alpha", true), skill("mid", true)),
            filesDir = tmp.root,
            generatedAt = generatedAt,
        )
        val names = read(File(File(root, ".cache"), "skills.json")).skills()
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(listOf("alpha", "mid", "zeta"), names)
    }
}
