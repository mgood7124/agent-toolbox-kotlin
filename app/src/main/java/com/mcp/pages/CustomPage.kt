package com.mcp.pages

import android.content.Context
import com.mcp.LogStore
import org.json.JSONObject
import java.io.File

/**
 * 用户自定义页面的声明（`filesDir/pages/<目录>/page.json`）。
 *
 * 为什么是「一个目录 + 一个 html」而不是数据库：用户要能**直接改文件**（用文件管理器、
 * 用终端、甚至用模型写），目录结构是最容易被外部工具操作的形态。
 *
 * 目录里必须有 `index.html`（页面本体）。`page.json` 可以没有，缺失时用目录名当标题。
 */
data class CustomPage(
    /** 目录名，同时是稳定 id。 */
    val id: String,
    /** 菜单里显示的名字。 */
    val title: String,
    /** 一句话说明（菜单里不显示，编辑页里显示）。 */
    val description: String = "",
    /** 目录绝对路径。 */
    val dir: File,
    /** 主页文件名，默认 index.html，允许改成别的。 */
    val entry: String = "index.html",
    /** 是否在扩展菜单里显示。 */
    val visible: Boolean = true,
    /**
     * 由哪个插件贡献（空 = 用户自己写的页面）。
     *
     * 插件可以往 `pages/` 里放整页界面（比如红队控制台），这些页面和用户手写的
     * 混在同一个列表里。没有这个字段的话，用户删掉一个插件带来的页面后，
     * 下次重扫又冒出来，而列表上完全看不出它是「插件的」还是「我的」。
     */
    val pluginId: String = "",
) {
    val entryFile: File get() = File(dir, entry)

    companion object {
        const val PAGE_JSON = "page.json"

        /**
         * 内置插件页的**目录 id**，同时也是列表里显示的名字。
         *
         * 名字里带 dsh-purge-community 是因为它的定位就是「插件自带的界面挂载点」：
         * 装的是谁、点开是谁的界面，一眼看得出来。改过名之后老目录靠 [LEGACY_PLUGIN_UI_IDS]
         * 迁移，用户的旧文件不会被丢下。
         */
        const val PLUGIN_UI_ID = "dsh-purge-community-ui"

        /** 历史目录名：升级时若存在就整体改名到 [PLUGIN_UI_ID]，不重建、不丢用户改动。 */
        private val LEGACY_PLUGIN_UI_IDS = listOf("_plugin_ui")
        const val DEFAULT_ENTRY = "index.html"

        /**
         * 扫描用户页面目录。
         *
         * 容错优先：`page.json` 写坏了、`index.html` 不在、目录名非法 —— 一律跳过该目录并记日志，
         * **不抛异常**。用户自己在文件管理器里乱建目录是常态，不能让聊天页或工具页打不开。
         */
        fun list(ctx: Context): List<CustomPage> {
            val root = rootDir(ctx)
            val dirs = root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") } ?: return emptyList()
            return dirs.sortedBy { it.name }.mapNotNull { dir ->
                runCatching { load(dir) }
                    .onFailure { e -> LogStore.w("PAGES", "页面目录 " + dir.name + " 读取失败: " + e.message) }
                    .getOrNull()
            }
        }

        /** 页面根目录：`filesDir/pages`（与 plugins 同级，方便用户一起备份）。 */
        fun rootDir(ctx: Context): File = File(ctx.filesDir, "pages").apply { runCatching { mkdirs() } }

        fun load(dir: File): CustomPage? {
            val id = dir.name
            // 目录名要能当文件名用：含 / 或 .. 的一律拒绝（防止用户建出越界路径）。
            if (id.isBlank() || id.contains('/') || id.contains("..")) return null
            val metaFile = File(dir, PAGE_JSON)
            var title = id
            var desc = ""
            var entry = DEFAULT_ENTRY
            var visible = true
            var pluginId = ""
            if (metaFile.isFile) {
                val obj = runCatching { JSONObject(metaFile.readText()) }.getOrNull()
                if (obj != null) {
                    title = obj.optString("title", id).ifBlank { id }
                    desc = obj.optString("description", "")
                    entry = obj.optString("entry", DEFAULT_ENTRY).ifBlank { DEFAULT_ENTRY }
                    visible = obj.optBoolean("visible", true)
                    pluginId = obj.optString("pluginId", "")
                }
            }
            // entry 不能越出目录：用户可能写 entry: "../../secret.html"。
            if (entry.contains("..")) entry = DEFAULT_ENTRY
            val page = CustomPage(id, title, desc, dir, entry, visible, pluginId)
            if (!page.entryFile.isFile) return null
            // 只认网页：入口是 .xml / .txt 时 WebView 打开只会白屏或报错，与其让用户
            // 对着白屏猜，不如这一页不出现，并在日志里写清原因。
            if (!isWebEntry(entry)) {
                LogStore.w("PAGES", "页面 " + id + " 的入口不是网页文件，已忽略：" + entry)
                return null
            }
            return page
        }


            /**
             * 插件界面页（dsh 插件的浏览器 bundle 挂载点）。
             *
             * 与 _plugin_panels 的区别：那一页画的是插件用**声明**提供的面板（数据在 host 侧），
             * 这一页跑的是插件**真正的前端代码**（React 组件树）。
             * 两者互不替代：有的插件只有面板、有的只有前端、有的都有。
             */


            /** 内置页上次写入时对应的 assets 内容哈希（存在 page.json 里）。 */
            private const val KEY_BUILTIN_HASH = "builtinHash"

            /** 内容哈希（SHA-256）。只用来判断「磁盘上这份还是不是我们写的」。 */
            private fun hashOf(text: String): String = try {
                val md = java.security.MessageDigest.getInstance("SHA-256")
                md.digest(text.toByteArray(Charsets.UTF_8)).joinToString("") {
                    Integer.toHexString(it.toInt() and 0xFF).padStart(2, '0')
                }
            } catch (e: Exception) {
                text.length.toString() + ":" + text.take(64).hashCode()
            }

            /**
             * 把历史目录名整体改名到当前 [PLUGIN_UI_ID]。
             *
             * 为什么用 rename 而不是「删旧建新」：这一页是**用户可见可改**的普通目录，
             * 他可能在里面加了东西（改过样式、贴了笔记）。删旧建新会把那些一并抹掉，
             * 而改名是原子的、无损的，改完那条「已被修改 → 跳过更新」的判断照样成立。
             *
             * 新目录已经存在时什么都不做：说明已经迁移过（或者用户自己建了一个），
             * 这时候再挪会覆盖掉当前版本。
             */
            private fun migrateLegacyPluginUi(ctx: Context) {
                val root = rootDir(ctx)
                val target = File(root, PLUGIN_UI_ID)
                if (target.exists()) return
                for (legacy in LEGACY_PLUGIN_UI_IDS) {
                    val old = File(root, legacy)
                    if (!old.isDirectory) continue
                    val ok = runCatching { old.renameTo(target) }.getOrDefault(false)
                    if (ok) {
                        LogStore.i("PAGES", "插件页目录已改名: " + legacy + " → " + PLUGIN_UI_ID)
                        return
                    }
                    // renameTo 跨挂载点会失败：退回「拷贝后删旧」，同样保住用户内容。
                    val copied = runCatching {
                        old.copyRecursively(target, overwrite = false)
                        old.deleteRecursively()
                        true
                    }.getOrDefault(false)
                    LogStore.w(
                        "PAGES",
                        "插件页目录改名失败，已尝试拷贝: " + legacy + " → " + PLUGIN_UI_ID + " ok=" + copied,
                    )
                    if (copied) return
                }
            }

            /**
             * 保证「插件界面」页存在，并跟随 APK 里的 assets 更新。
             *
             * 这一页是从 assets 复制到 filesDir/pages/dsh-purge-community-ui/index.html 的（用户可见、可删）。
             * 早先的实现是「文件存在就 return true」，于是只在首次启动生成一次，
             * 之后任何 assets 改动都不生效。
             *
             * 真机现场（2026-12-02）：插件界面页加了「界面组件开关」，
             * 打包安装后打开页面，一个开关都没有 —— 设备上那份 index.html 还是旧版。
             *
             * 覆盖规则（顺序不能变）：
             *  1. 目录不存在 → 建目录 + 写文件 + 记哈希（首次安装）；
             *  2. 目录在、html 不在 → 用户主动停用，不重建（既有语义）；
             *  3. html 在 → 比对哈希：磁盘哈希 == 记录的内置哈希就覆盖，否则保留用户的版本。
             *
             * 老版本页面没有记录哈希。这时按需要更新一次处理：这是系统生成页，
             * 用户手改的概率远低于「因为永不更新而卡在旧版」的概率。
             */
            fun ensurePluginUiPage(ctx: Context): Boolean {
                migrateLegacyPluginUi(ctx)
                val dir = File(rootDir(ctx), PLUGIN_UI_ID)
                val html = File(dir, DEFAULT_ENTRY)
                val metaFile = File(dir, PAGE_JSON)
                // assets 是权威版本：读不到（打包漏了）时什么都不做，绝不拿空串覆盖用户的页面。
                val asset = runCatching {
                    ctx.assets.open("pages/plugin-ui.html").bufferedReader().use { it.readText() }
                }.getOrNull() ?: return html.isFile
                val assetHash = hashOf(asset)

                val meta = runCatching {
                    if (metaFile.isFile) JSONObject(metaFile.readText()) else JSONObject()
                }.getOrDefault(JSONObject())
                val lastBuiltin = meta.optString(KEY_BUILTIN_HASH, "")

                fun writeAll() {
                    html.writeText(asset)
                    // 标题就是目录名：列表里显示什么、点进去看到什么，两处一致。
                    // 老目录迁移过来时 page.json 里可能还写着旧标题，这里一并覆盖。
                    meta.put("title", PLUGIN_UI_ID)
                    if (meta.optString("description", "").isBlank()) {
                        meta.put("description", "运行插件自带的前端界面（dsh 的 client bundle）")
                    }
                    if (meta.optString("entry", "").isBlank()) meta.put("entry", DEFAULT_ENTRY)
                    if (!meta.has("visible")) meta.put("visible", true)
                    meta.put(KEY_BUILTIN_HASH, assetHash)
                    metaFile.writeText(meta.toString(2))
                }

                if (!dir.exists()) {
                    if (!dir.mkdirs()) return false
                    runCatching { writeAll() }.onFailure { e ->
                        LogStore.w("PAGES", "插件页写入失败: " + e.message)
                        return false
                    }
                    LogStore.i("PAGES", "已生成插件页: " + PLUGIN_UI_ID)
                    return true
                }
                // 目录在、html 不在 = 用户删了 html 想停用它，不重建（既有语义）。
                if (!html.isFile) return false

                val curHash = hashOf(runCatching { html.readText() }.getOrDefault(""))
                if (curHash == assetHash) return true
                if (lastBuiltin.isNotEmpty() && curHash != lastBuiltin) {
                    LogStore.w(
                        "PAGES",
                        "插件页已被修改，跳过更新（删掉 pages/" + PLUGIN_UI_ID + " 可恢复内置版本）",
                    )
                    return true
                }
                runCatching { writeAll() }.onFailure { e ->
                    LogStore.w("PAGES", "插件页更新失败: " + e.message)
                    return true
                }
                LogStore.i("PAGES", "插件页已更新到内置版本: " + PLUGIN_UI_ID)
                return true
            }
    
            /**
             * 「插件面板」聚合页的目录 id。
             *
             * ⚠️ **不再自动生成**（早期版本会自动建，结果删了又回来，观感是「删不掉」）。
             * 现在它只是一段历史遗留的目录名：老用户机器上可能还留着，
             * 列表里照常显示、也能正常删除；新装用户不会看到它。
             *
             * 保留这个常量是为了让「删除」不再被特殊拦住 —— 内置页和普通页一视同仁。
             */
            /**
             * 早期自动生成的「插件面板」聚合页用户名（不再创建，只为兼容旧注释引用）。
             *
             * 现在**没有任何代码读它** —— 那一页已经彻底下线，
             * 机器上如果还留着就是普通页面，用户可自行删除。
             */
            @Suppress("unused")
            const val LEGACY_PLUGIN_PANELS_ID = "_plugin_panels"

            // 早期版本会在用户目录里建 _plugin_panels 并写入 html，后来改成不自动生成，
            // 但老机器上那份还在。它的删除走普通页面的同一条路径（confirmDelete → delete），
            // 不需要额外的清理逻辑 —— 所以这里没有任何特判。
    
            /** 新建一个空页面目录，返回它的 id；目录已存在返回 null。 */
        fun create(ctx: Context, id: String): CustomPage? {
            if (!isValidId(id)) return null
            val dir = File(rootDir(ctx), id)
            if (dir.exists()) return null
            if (!dir.mkdirs()) return null
            File(dir, DEFAULT_ENTRY).writeText(templateHtml(id))
            File(dir, PAGE_JSON).writeText(templateMeta(id))
            LogStore.i("PAGES", "已创建自定义页面: " + id)
            return load(dir)
        }

        fun delete(ctx: Context, id: String): Boolean {
            if (!isValidId(id)) return false
            val dir = File(rootDir(ctx), id)
            if (!dir.isDirectory) return false
            val ok = runCatching { dir.deleteRecursively() }.getOrDefault(false)
            if (ok) LogStore.i("PAGES", "已删除自定义页面: " + id)
            return ok
        }

        /**
             * 入口必须是能被 WebView 直接渲染的网页文件。
             *
             * 自定义页面的容器是 WebView，不是 XML 布局渲染器 —— 放 .xml 进去只会得到
             * ERR_FILE_NOT_FOUND / 空白页。要自定义布局，请用 HTML 写（结构一样自由）。
             */
            fun isWebEntry(entry: String): Boolean {
                val ext = entry.substringAfterLast('.', "").lowercase()
                return ext in setOf("html", "htm", "xhtml", "svg")
            }
    
            /** id 只允许字母数字下划线和短横，且不能以点开头。 */
        fun isValidId(id: String): Boolean =
            id.isNotBlank() && id.length <= 48 && id[0] != '.' &&
                id.all { it.isLetterOrDigit() || it == '_' || it == '-' }

        /** 新建页面的初始 HTML：给一段能直接跑的最小骨架，用户改就行。 */
        fun templateHtml(title: String): String = """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
              <title>$title</title>
              <style>
                :root { color-scheme: dark light; }
                body {
                  margin: 0; padding: 20px;
                  font-family: system-ui, -apple-system, "PingFang SC", sans-serif;
                  background: #15121c; color: #e8e3f0;
                }
                h1 { font-size: 20px; margin: 0 0 8px; }
                p  { font-size: 13px; line-height: 1.7; color: #9b91ad; }
                button {
                  font: inherit; font-size: 13px; padding: 8px 16px; border-radius: 999px;
                  border: 1px solid rgba(255,255,255,.28); background: rgba(127,82,255,.25);
                  color: #e8e3f0; cursor: pointer;
                }
                pre { background: rgba(255,255,255,.06); padding: 12px; border-radius: 10px; overflow: auto; }
                /* 插件槽位：垫片只给每条组件套一个 .dsh-slot-cell，一行 CSS 都不注入。
                   shell.overlay 是整屏浮层，必须自己写成透传层 ——
                   不写这三行，它会盖住页面所有可点击内容（表现：整页点不动）。 */
                [data-dsh-slot="shell.overlay"],
                [data-dsh-slot="shell.overlay"] > .dsh-slot-cell { pointer-events: none; }
                [data-dsh-slot="shell.overlay"] > .dsh-slot-cell > * { pointer-events: auto; }
              </style>
            </head>
            <body>
              <h1>$title</h1>
              <p>这是一个自定义页面。直接改本目录下的 index.html 就能改它的样子与行为。</p>
              <button onclick="run()">跑一段 JS</button>
              <pre id="out"></pre>

              <!--
                插件挂载点：写一个带 data-dsh-slot 的容器就够了。

                宿主在页面加载完（onPageFinished）后自动注入垫片并调
                DshUiHost.bootAll() —— 一键完成「声明槽位 → 拉禁用集合 → 逐个 boot → 重铺」，
                页面里不用写任何挂载代码。页面上没有这个容器时宿主直接 return，零开销。

                槽位名用插件实际注册的那个（内置的三个：
                  shell.overlay / sidebar.footer.action / conversation.session.header.utilities）。
                不想要插件界面就删掉下面这一行。
              -->
              <div data-dsh-slot="shell.overlay"></div>
              <script>
                function run() {
                  // window.AppBridge 是宿主注入的桥：可以在这里调工具、读信息。
                  // 桥的方法全部**同步**返回字符串，要自己 JSON.parse —— 这里不用 await。
                  var bridge = window.AppBridge;
                  var info = bridge ? bridge.info() : "没有桥（可能不在 App 内打开）";
                  document.getElementById("out").textContent = info;
                }
              </script>
            </body>
            </html>
        """.trimIndent()

        fun templateMeta(title: String): String = JSONObject()
            .put("title", title)
            .put("description", "自定义页面")
            .put("entry", DEFAULT_ENTRY)
            .put("visible", true)
            .toString(2)
    }
}
