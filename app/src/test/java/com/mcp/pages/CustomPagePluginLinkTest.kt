package com.mcp.pages
    
    import org.junit.Assert.assertTrue
    import org.junit.Test
    import java.io.File
    
    /**
     * **自定义页面 ↔ 插件联动**（源码契约）。
     *
     * 用户原话：「自定义页面和插件联动不强」。
     *
     * 现场：自定义页面是个孤岛 —— 有自己的 WebView、自己的桥，但从不加载插件垫片。
     * 用户在页面里写 `<div data-dsh-slot="shell.overlay">` 是死代码：容器在，
     * 没有任何东西往里挂。插件那边也只能往三个硬编码槽位注册，两边完全不通。
     */
    class CustomPagePluginLinkTest {
    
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
    
        private fun fragment() = read("src/main/java/com/mcp/pages/CustomPageFragment.kt")
        private fun shim() = read("src/main/assets/dsh/dsh_client_host.js")
    
        @Test
        fun `垫片提供一键启动`() {
            val s = shim()
            assertTrue("要有 bootAll", s.contains("function bootAll(bridges)"))
            assertTrue("要暴露给页面", s.contains("bootAll(bridges) { return bootAll(bridges); }"))
            // 零成本：页面没声明槽位就立刻返回，老页面完全不受影响
            assertTrue("没槽位直接返回", s.contains("if (out.slots.length === 0) return out;"))
            // 注册 id 与插件 id 常常不同（包名 dsh-purge-community，注册 id dsh-purge）
            assertTrue("要按注册表找模块 id", s.contains("const regIds = Array.from(factories.keys());"))
            assertTrue("boot 之后要重铺", s.contains("try { slots.renderAll(); }"))
        }
    
        @Test
        fun `自定义页面加载后挂插件`() {
            val f = fragment()
            assertTrue("要在 onPageFinished 注入", f.contains("override fun onPageFinished(view: WebView, url: String)"))
            assertTrue("注入了引导脚本", f.contains("PLUGIN_HOST_JS"))
            // 页面里没有槽位容器就什么都不做 —— 老页面零成本、不白屏
            assertTrue("前置判据", f.contains("if (!document.querySelector('[data-dsh-slot]')) return;"))
            // 失败只 console.error，绝不抛给页面：用户写的界面不能因为插件挂了而整体不可用
            assertTrue("失败不抛", f.contains("console.error('[插件] 自定义页面挂载失败"))
            assertTrue("404 页不挂", f.contains("if (page == null) return"))
        }
    
        @Test
        fun `插件拓扑变化推给自定义页面`() {
            // 自定义页面是独立 WebView，不在 ChatBridge 的实例列表里，收不到 emit
            val runtime = read("src/main/java/com/mcp/composition/ToolRuntime.kt")
            assertTrue("要有监听器表", runtime.contains("private val topologyListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()"))
            assertTrue("要有注册", runtime.contains("fun addTopologyListener(listener: () -> Unit)"))
            assertTrue("拓扑变化要通知", runtime.contains("notifyTopologyListeners(reason)"))
            // 重扫这条路径也要通知（新导入的插件同样要出现在已打开的页面上）
            assertTrue("重扫也要通知", runtime.contains("notifyTopologyListeners(\"插件重扫\")"))
            val f = fragment()
            assertTrue("页面要注册", f.contains("addTopologyListener(topologyListener)"))
            assertTrue("销毁要注销", f.contains("removeTopologyListener(topologyListener)"))
            // 回调可能来自任意线程，WebView 只能主线程碰
            assertTrue("要切主线程", f.contains("webView?.post {"))
            assertTrue("重铺入口", f.contains("window.__dshReload && window.__dshReload()"))
        }
    
        @Test
        fun `页面列表标出插件来源`() {
            val page = read("src/main/java/com/mcp/pages/CustomPage.kt")
            assertTrue("要记来源", page.contains("val pluginId: String = \"\","))
            assertTrue("要能读出来", page.contains("pluginId = obj.optString(\"pluginId\", \"\")"))
            assertTrue("内置页 id 是公共常量", page.contains("const val PLUGIN_UI_ID = \"dsh-purge-community-ui\""))
                assertTrue("历史目录要能迁移", page.contains("LEGACY_PLUGIN_UI_IDS = listOf(\"_plugin_ui\")"))
                assertTrue("迁移用 rename 而非删除", page.contains("old.renameTo(target)"))
            val list = read("src/main/java/com/mcp/pages/CustomPagesFragment.kt")
            assertTrue("列表里要标", list.contains("page.id == CustomPage.PLUGIN_UI_ID -> \"内置\""))
            assertTrue("插件页面要标", list.contains("page.pluginId.isNotBlank() -> \"插件 \" + page.pluginId"))
        }
        @Test
        fun `桥把新增 API 报给页面`() {
            val f = fragment()
            // 页面要能自己发现能力，不该靠猜
            assertTrue("info 要列 disabledSlots", f.contains("\"disabledSlots\", \"setSlotEnabled\","))
        }

    @Test
    fun `自定义页面不承担插件管理`() {
        // 用户：「去掉自定义页面的插件管理吧，没用」。
        // 这一页只做「用户的 html 应用」；插件的装 / 卸 / 启停 / 细粒度全在设置页。
        val list = read("src/main/java/com/mcp/pages/CustomPagesFragment.kt")
        assertTrue("不得再画插件区", !list.contains("renderPlugins("))
        assertTrue("不得再有虚拟插件页", !read("src/main/java/com/mcp/pages/CustomPage.kt")
            .contains("PLUGIN_PAGE_PREFIX"))
        assertTrue("垫片不再有 only 参数", !shim().contains("function bootAll(bridges, options)"))
    }
}