package com.mcp.composition.plugin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 插件界面垫片（assets/dsh/dsh_client_host.js）的**契约测试**。
 *
 * 这一层出错的表现是「页面白屏」或「组件不刷新」，全都看不出原因，
 * 所以把关键契约钉成静态断言：
 *  · 插件 require 的六个 React API 必须都在；
 *  · hooks 必须按下标存（顺序不稳定就会串状态）；
 *  · setState 必须触发重渲染；
 *  · useEffect 的清理与依赖比较必须有；
 *  · slots 的 register/inject/declare 语义不能退化成空实现；
 *  · 未注册模块的 require 必须抛错，不能返空对象。
 */
class DshClientHostShimTest {

    private val shim: String by lazy {
        val candidates = listOf(
            File("src/main/assets/dsh/dsh_client_host.js"),
            File("../app/src/main/assets/dsh/dsh_client_host.js"),
            File("../../app/src/main/assets/dsh/dsh_client_host.js"),
        )
        val f = candidates.firstOrNull { it.isFile } ?: error("找不到 dsh_client_host.js")
        f.readText().replace("\r\n", "\n")
    }

    @Test
    fun `插件用到的 React API 必须都在`() {
        // 实测 dsh-purge 前端只用了这六个；缺一个就是运行期 undefined。
        for (name in listOf("createElement", "useState", "useEffect", "useRef", "useCallback", "useMemo")) {
            assertTrue("React.$name 缺失：插件调用时会抛 is not a function", shim.contains("$name") || shim.contains("    $name("))
        }
        assertTrue("class 组件要靠 Component + setState", shim.contains("Component: function Component"))
        assertTrue("必须实现 setState", shim.contains("prototype.setState"))
    }

    @Test
    fun `hooks 必须按下标存`() {
        assertTrue(
            "hooks 必须按下标索引存在实例上：顺序不稳定会把 A 组件状态串到 B",
            shim.contains("inst.hooks[i]") || shim.contains("hooks.push"),
        )
        assertTrue("必须有游标", shim.contains("hookIndex"))
    }

    @Test
    fun `setState 必须触发重渲染且同轮合并`() {
        assertTrue("setState 必须调度渲染", shim.contains("scheduleRender(inst)"))
        assertTrue(
            "同一次事件里连续 set 要合并成一次渲染（否则会渲染风暴）",
            shim.contains("instance.dirty") && shim.contains("Promise.resolve().then"),
        )
    }

    @Test
    fun `useEffect 必须比依赖并跑清理`() {
        assertTrue("effect 必须比对依赖", shim.contains("sameDeps(prevDeps, eff.deps)"))
        assertTrue("effect 必须能在依赖变化/卸载前清理", shim.contains("value.cleanup"))
    }

    @Test
    fun `槽位三件套不能是空实现`() {
        assertTrue("slots.register 必须真的存下来", shim.contains("items.set(name, list)"))
        assertTrue("slots.inject 必须等待槽位存在", shim.contains("waiting.set(name, list)"))
        assertTrue("必须有 declare 让页面告知容器就绪", shim.contains("declare(name)"))
        assertTrue("槽位必须能渲染进页面容器", shim.contains("data-dsh-slot"))
        // 每条注册项要包一层定位容器：插件的 fixed 元素否则会脱离父容器、压住系统栏。
        assertTrue("槽位每条要有包裹层", shim.contains("dsh-slot-cell"))
        assertTrue("包裹层必须是定位容器", shim.contains("cell.style.position"))
    }

    @Test
    fun `require 取不到必须抛错而不是返空`() {
        assertTrue(
            "未注册模块必须抛：返 {} 会让插件以为拿到服务，然后在下游炸开",
            shim.contains("既不是平台 seed 词"),
        )
        assertTrue("seed 表至少要有 react", shim.contains("react: React"))
    }

    @Test
    fun `组件出错必须留下痕迹`() {
        assertTrue("错误要收集到全局数组，页面能显示", shim.contains("__DSH_UI_ERRORS__"))
        assertTrue("渲染失败要给错误节点，不能白屏", shim.contains("function errorNode"))
        assertFalse("不能在 catch 里静默吞掉", shim.contains("catch (e) {}"))
    }

    @Test
    fun `插件界面页必须声明槽位并展示错误`() {
        val page = listOf(
            File("src/main/assets/pages/plugin-ui.html"),
            File("../app/src/main/assets/pages/plugin-ui.html"),
            File("../../app/src/main/assets/pages/plugin-ui.html"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 plugin-ui.html")
        assertTrue("页面必须有槽位容器", page.contains("data-dsh-slot"))
        assertTrue("页面必须取垫片", page.contains("dshClientHost"))
        assertTrue("页面必须取插件前端代码", page.contains("clientBundleCode"))
        assertTrue("失败必须显示在页面上", page.contains("errBox"))
        // 桥名必须是宿主注册的那个（addJavascriptInterface(..., "AppBridge")）。
        // 写错会得到 undefined，然后整页停在「桥不可用」—— 看起来像功能没做。
        assertFalse("桥名不能写成 Pages（宿主注册的是 AppBridge）", page.contains("typeof Pages"))
        assertTrue("必须用 AppBridge", page.contains("typeof AppBridge"))
        // 安全区：这一页全屏沉浸，WebView 不提供 env(safe-area-inset-*)，得由宿主给。
        assertTrue("必须读宿主的安全区", page.contains("safeArea()"))
        assertTrue("必须折算 devicePixelRatio（宿主给的是 px）", page.contains("devicePixelRatio"))
        assertTrue("旋屏后要重算", page.contains("applySafeArea()"))
        // 只「问一次」不够：onCreateView 时 inset 还没派发，问到的全是 0。
        // 必须同时接受宿主在 attach 之后推过来的值。
        assertTrue("必须导出台 __dshSafeArea 给宿主回调", page.contains("window.__dshSafeArea"))
        assertTrue("box-sizing 必须写在 CSS 里（首帧也不能溢出）", page.contains("box-sizing:border-box"))
        // 插件浮窗是 position:fixed —— 包含块落在视口时，父容器 padding 完全无效，
        // 表现就是「浮窗贴边压住状态栏」。必须让 #app / 槽位建立包含块。
        assertTrue("槽位容器必须是定位包含块", page.contains("contain:paint") || page.contains("position:relative"))
        assertTrue("槽位容器要能承载 fixed 子元素", page.contains(".slot-box{") && page.contains("position:relative;overflow:auto"))
        // 插件有服务端无前端时，页面必须**明说**，不能显示成「什么都没有」。
        assertTrue("必须区分 hasClient", page.contains("hasClient"))
        assertTrue("必须把无界面的插件列出来", page.contains("noClient"))
        // hub 已经是 window.DshUiHost 本身，不能再点一层。
        // 写成 hub.DshUiHost.bootClient 会得到「Cannot read properties of undefined」。
        // 只扫**代码行**：注释里写「不要用 hub.DshUiHost」是必要的说明，不该被判违规。
        val codeLines = page.lines().filterNot { l ->
            val t = l.trim()
            t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
        }
        assertTrue("不能写成 hub.DshUiHost.xxx（hub 本身就是它）", codeLines.none { it.contains("hub.DshUiHost") })
        assertTrue("必须直接调 hub.bootClient", codeLines.any { it.contains("hub.bootClient(") })
        // 模块 id 必须取自注册表：插件目录名（dsh-purge-community）与
        // 它注册的模块 id（dsh-purge）可以完全不同。
        assertTrue("必须先查 hub.modules()", codeLines.any { it.contains("hub.modules()") })
        assertFalse("不能直接 hub.bootClient(id) 拿插件 id 去调", codeLines.any { it.contains("hub.bootClient(id)") })
    }

    @Test
    fun `插件 HTTP 路由的 fetch 必须改道宿主`() {
        // 页面是 file:// 打开的：插件前端的 fetch('/redteam/api') 会被解析成
        // file:///redteam/api 并被 WebView 拦掉（面板于是永远空着）。
        // 垫片必须把它改成由宿主桥 dshWebPost 代发，并包出 Response 形状。
        assertTrue("垫片必须导出 installFetchBridge", shim.contains("installFetchBridge: installFetchBridge"))
        assertTrue("根相对路径必须交给宿主代发", shim.contains("bridges.dshWebPost("))
        assertTrue("回执要包成 Response 形状", shim.contains("bridgeResponse(raw)"))
        assertTrue("必须提供 .json()", shim.contains("json: function ()"))
        // 宿主回 no_route（不是 dsh 的路由）时要交回真 fetch —— 桌面端的 /web/api/ 也走根相对。
        assertTrue("no_route 必须回退真 fetch", shim.contains("data.code === \"no_route\""))
    }
}
