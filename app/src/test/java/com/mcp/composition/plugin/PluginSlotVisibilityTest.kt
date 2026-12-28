package com.mcp.composition.plugin
    
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * **插件界面入口的细粒度开关**（源码契约）。
     *
     * 起因（用户原话）：「插件启用之后它的 UI 入口到底显示不显示，开哪个 UI，
     * 这才是细粒度」—— 他要的不是工具/技能那一层，而是**插件往宿主界面上塞的入口**。
     *
     * 现场：dsh-purge-community 启用后注册了 7 个界面组件
     * （shell.overlay 浮层 5 个、sidebar.footer.action 1 个、会话头工具 1 个），
     * 而整插件开关只能全给或全不给 —— 想留红队控制台、只关那个常驻浮窗，做不到。
     */
    class PluginSlotVisibilityTest {
    
        private fun read(rel: String): String {
            val bases = generateSequence(File("").absoluteFile) { it.parentFile }.take(5).toList()
            for (base in bases) {
                for (r in listOf(rel, "app/$rel")) {
                    val f = File(base, r)
                    if (f.isFile) return f.readText()
                }
            }
            error("找不到文件：$rel")
        }
    
        private fun shim() = read("src/main/assets/dsh/dsh_client_host.js")
        private fun page() = read("src/main/assets/pages/plugin-ui.html")
        private fun chat() = read("src/main/assets/chat.html")
        private fun granular() = read("src/main/java/com/mcp/composition/plugin/PluginGranular.kt")
    
        @Test
        fun `垫片按宿主偏好跳过被关掉的入口`() {
            val s = shim()
            assertTrue("要有禁用集合", s.contains("disabled: new Set()"))
            assertTrue("要有判定函数", s.contains("isDisabled(entry, name)"))
            // 键必须带槽位名：入口 id 是插件自己给的，同一插件在两个槽位里可能同名
            assertTrue("键格式 pluginId|槽位|入口id", s.contains("entry.pluginId + \"|\" + name + \"|\" + entry.id"))
            assertTrue("渲染时过滤", s.contains("const list = all.filter(function (e) { return !slots.isDisabled(e, name); });"))
            // 全被关掉时要留痕，页面据此显示「已全部关闭」而不是空白
            assertTrue("标记全关", s.contains("data-dsh-hidden"))
        }
    
        @Test
        fun `入口归属在 register 那一刻认领`() {
            val s = shim()
            assertTrue("register 要记 pluginId", s.contains("pluginId: slots.currentPluginId || \"\""))
            assertTrue("bootClient 要设当前插件", s.contains("slots.currentPluginId = id;"))
            // finally 必须还原：套娃 boot 时后面那个插件会顶替前面那个的归属
            assertTrue("bootClient 要还原", s.contains("slots.currentPluginId = prevPluginId;"))
        }
    
        @Test
        fun `两页共用同一份偏好`() {
            // 插件界面页：从页面桥拉
            assertTrue("页面桥要有 disabledSlots", page().contains("b.disabledSlots()"))
            assertTrue("页面桥要有 setSlotEnabled", page().contains("b.setSlotEnabled("))
            // 聊天页：从 ChatBridge 拉，且必须早于 bootClient
            val c = chat()
            assertTrue("聊天页要拉禁用集合", c.contains("window.ChatBridge.dshDisabledSlots()"))
            val pull = c.indexOf("dshDisabledSlots()")
            val boot = c.indexOf("hub.bootClient(target)")
            assertTrue("拉取必须在 bootClient 之前（否则先闪一下再消失）", pull in 1 until boot)
            // 变更要广播回聊天页，否则「关了浮窗回聊天页它还在」
            assertTrue("变更要广播", c.contains("pluginSlotVisibility"))
        }
    
        @Test
        fun `入口开关不整包重载`() {
            // 入口显隐是纯前端的事，走 reloadAll 会把工具注册表整个拆了重建，代价与收益不成比例
            val f = read("src/main/java/com/mcp/pages/CustomPageFragment.kt")
            val at = f.indexOf("fun setSlotEnabled(")
            assertTrue("页面桥要有 setSlotEnabled", at > 0)
            val body = f.substring(at, minOf(f.length, at + 1200))
            assertTrue("写偏好", body.contains("PluginGranular"))
            assertTrue("不重载插件", !body.contains("reloadAll"))
        }
    
        @Test
        fun `读端不按插件清单过滤（否则勾选框弹回去）`() {
            // 写端用模块 id（dsh-purge），读端曾经用包名（dsh-purge-community）过滤，
            // 于是用户勾掉之后重绘查不到记录 → 全显示 → 勾选框弹回 → 看起来「点不动」。
            val g = granular()
            assertTrue("必须有全量导出", g.contains("fun allDisabledSlotKeysFromPrefs(context: Context): List<String>"))
            assertTrue("要扫偏好而不是清单", g.contains("for ((k, v) in p.all)"))
            // 两个桥都必须改用全量版本
            assertTrue("聊天页桥用全量", read("src/main/java/com/mcp/ChatBridge.kt")
                .contains("allDisabledSlotKeysFromPrefs(context)"))
            assertTrue("页面桥用全量", read("src/main/java/com/mcp/pages/CustomPageFragment.kt")
                .contains("allDisabledSlotKeysFromPrefs(ctx)"))
            // 关键：不能再出现「按 enabledBundles 的 id 过滤后再导出」的写法
            assertTrue("页面桥不得按清单过滤", !read("src/main/java/com/mcp/pages/CustomPageFragment.kt")
                .contains("allDisabledSlotKeys(ctx, ids)"))
        }
    
        @Test
        fun `勾选后立刻重铺槽位且失败可见`() {
            val p = page()
            assertTrue("要有统一重绘", p.contains("function repaintSwitches(note)"))
            assertTrue("点击后重绘", p.contains("repaintSwitches(\"\");"))
            // 写失败必须把勾改回去并说明原因，静默弹回等于让用户以为没点到
            assertTrue("失败要可见", p.contains("repaintSwitches(\"写入失败：\""))
            assertTrue("失败要把勾改回", p.contains("cb.checked = !want;"))
        }
    
        @Test
        fun `Granular 里有 slot 类别与键格式`() {
            val g = granular()
            assertTrue("要有 SLOT 类别", g.contains("SLOT(\"slot\", \"界面入口\")"))
            assertTrue("键要带槽位名", g.contains("fun slotName(slot: String, entryId: String): String = slot + \"#\" + entryId"))
            // 导出给垫片的是**三段**键（pluginId|槽位|入口id），偏好里存的是两段
            // （slot:槽位#入口id）；转换由 toShimKey 负责，见 PluginGranularTest 里那条用例。
            assertTrue("导出要拆成三段", g.contains("pluginId + \"|\" + slotAndId.substring(0, sep) + \"|\" + slotAndId.substring(sep + 1)"))
        }
    }
    