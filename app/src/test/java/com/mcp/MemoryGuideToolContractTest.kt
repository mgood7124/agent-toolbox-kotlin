package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 记忆提示词 ↔ 真实工具的**防漂移**契约。
 *
 * 规范文本里点名了 `mind_save / mind_search / mind_get / mind_list / mind_forget`。
 * 这几个名字一旦与实际注册的工具对不上，模型会照着提示词去调一个不存在的工具：
 * 工具层回 `unknown tool`，用户看到的是「它明明说要记，却报错了」。
 *
 * 三条断言：
 *  1. 规范里出现的每个 `mind_*` 都必须在 MemoryTools.kt 里以 `tool("...")` 注册；
 *  2. 这些工具必须归到 ToolGroups 的 MEMORY 集合（否则会掉进「其它」组，
 *     用户在工具页找不到整组开关，也无法整组关闭）；
 *  3. 工具名必须仍是 `mind_` 前缀（分组靠前缀兜底，改名会静默换组）。
 */
class MemoryGuideToolContractTest {

    private fun read(vararg candidates: String): String {
        val hit = candidates.map(::File).firstOrNull { it.exists() }
            ?: error("找不到文件，尝试过：" + candidates.joinToString())
        return hit.readText()
    }

    @Test
    fun `规范点名的记忆工具都已注册且分组正确`() {
        val guide = read(
            "../core/src/main/kotlin/com/mcp/core/prompt/MemoryPromptGuide.kt",
            "core/src/main/kotlin/com/mcp/core/prompt/MemoryPromptGuide.kt",
        )
        val tools = read(
            "src/main/java/com/mcp/MemoryTools.kt",
            "../app/src/main/java/com/mcp/MemoryTools.kt",
        )
        val groups = read(
            "../core/src/main/kotlin/com/mcp/core/tool/ToolGroups.kt",
            "core/src/main/kotlin/com/mcp/core/tool/ToolGroups.kt",
        )

        val named = Regex("""mind_[a-z_]+""").findAll(guide).map { it.value }.toSet()
        assertTrue("规范里一个记忆工具都没点名，提示词失效了", named.size >= 4)

        val registered = Regex("""tool\("(mind_[a-z_]+)"\)""")
            .findAll(tools).map { it.groupValues[1] }.toSet()
        for (name in named) {
            assertTrue("规范提到 $name，但 MemoryTools.kt 没有注册它（模型会撞 unknown tool）", name in registered)
            assertTrue("工具名 $name 不符合 mind_ 前缀（分组会掉进「其它」）", name.startsWith("mind_"))
        }

        // ToolGroups 的 MEMORY 集合：取 `private val MEMORY = setOf(...)` 那一段。
        val blockStart = groups.indexOf("private val MEMORY = setOf(")
        assertTrue("ToolGroups 缺少 MEMORY 工具组", blockStart >= 0)
        val block = groups.substring(blockStart, groups.indexOf(")", blockStart))
        for (name in named) {
            assertTrue("$name 未登记进 ToolGroups.MEMORY（工具页无法整组管理）", block.contains("\"$name\""))
        }
    }

    @Test
    fun `STR 数组 tags 必须按可选参数声明而不是写在 block 里`() {
        // 真机坑：array("tags", STRING) { description = ...; required = false } 的 block
        // 只在 element=OBJECT 时执行，STRING 数组的 block 被完全忽略 → schema 里 tags
        // 变成「必填且无说明」，模型每次首调不带 tags 就被参数校验拒掉。
        val tools = read(
            "src/main/java/com/mcp/MemoryTools.kt",
            "../app/src/main/java/com/mcp/MemoryTools.kt",
        )
        val wrong = Regex("""array\(\s*"tags",\s*com\.mcp\.toolbox\.ParamType\.STRING\s*\)\s*\{""")
        assertTrue(
            "mind_save / mind_search 的 tags 又写成 block 配置：非 OBJECT 数组的 block 不执行，tags 会变必填且无描述",
            !wrong.containsMatchIn(tools)
        )
        val right = Regex(
            """array\(\s*"tags",\s*com\.mcp\.toolbox\.ParamType\.STRING,\s*required\s*=\s*false,\s*description\s*="""
        )
        val decls = right.findAll(tools).count()
        assertTrue("mind_save 与 mind_search 的 tags 都应以 required=false + description 声明，实际匹配 $decls 处", decls >= 2)
    }

    @Test
    fun `规范要求同主题更新，工具必须真的能按 id 更新`() {
        // 这条是「规范说了、工具做不到」的防回归：原先 mind_save 只按
        // 「标题 + 正文完全一致」去重，正文一改就是新条目 —— 模型照着「更新原条目」
        // 做也做不到，同一主题会越记越碎。带 id 的局部更新是这句话的可执行路径。
        val guide = read(
            "../core/src/main/kotlin/com/mcp/core/prompt/MemoryPromptGuide.kt",
            "core/src/main/kotlin/com/mcp/core/prompt/MemoryPromptGuide.kt",
        )
        assertTrue("规范应教模型带 id 更新已有条目", guide.contains("带上它的 id"))

        val tools = read(
            "src/main/java/com/mcp/MemoryTools.kt",
            "../app/src/main/java/com/mcp/MemoryTools.kt",
        )
        val start = tools.indexOf("fun mindSave(")
        assertTrue("找不到 mindSave", start >= 0)
        val end = tools.indexOf("/** mind_search", start)
        assertTrue("找不到 mind_search 分界", end > start)
        val block = tools.substring(start, end)
        assertTrue("mind_save 必须声明 id 参数", block.contains("string(\"id\")"))
        assertTrue("带 id 的分支必须走局部更新", block.contains("MemoryHub.update(context, id)"))
        assertTrue("新建路径必须保留", block.contains("MemoryHub.save("))

        val hub = read(
            "app/src/main/java/com/mcp/memory/MemoryHub.kt",
            "../app/src/main/java/com/mcp/memory/MemoryHub.kt",
        )
        assertTrue(
            "update 改了正文/标签后必须重抽实体（否则实体检索仍指向旧内容）",
            hub.contains("entities = EntityExtractor.extract("),
        )
    }

    @Test
    fun `规范必须说明空库也能开始记`() {
        // 与 core 的 MemoryPromptGuideTest 重复了一点点，但这条是产品语义：
        // 「库是空的」不等于「没事可做」，否则第一次记录永远等不到触发。
        val guide = read(
            "../core/src/main/kotlin/com/mcp/core/prompt/MemoryPromptGuide.kt",
            "core/src/main/kotlin/com/mcp/core/prompt/MemoryPromptGuide.kt",
        )
        assertTrue("空库提示缺失", guide.contains("记忆库目前是空的"))
        assertTrue("缺少「不用先问」的授权语义", guide.contains("不必先问"))
    }
}
