# 插件 UI 扩展（渲染协议 v1）

> 状态：**设计稿**。钩子能力（`docs/plugin-system.md` §2.5）已落地；本文描述如何让插件
> 往聊天界面贡献一块自己的面板，以及为什么它只能是「受限的声明式渲染」而不能是任意布局。

## 1. 一句话

插件**不写任何界面代码**，只返回一份 JSON 描述「要显示什么」；宿主把它翻译成原生视图，
画在预留好的插槽里。插件的 JS/TS 永远不接触 View、不接触页面 DOM。

## 2. 为什么不做「插件渲染自己的界面」

| 方案 | 本 App 的处境 |
|---|---|
| 插件提供 HTML/Fragment | 要在宿主进程里跑任意 UI 代码，等于把沙箱开到界面层；一次崩溃就是整个聊天页挂掉 |
| 插件提供 Compose 代码 | 宿主没有 Compose 运行时依赖注入的扩展点，且同样要求执行插件代码 |
| **JSON 声明式渲染（本文）** | 插件只产出数据，宿主负责画。能力受限，但崩溃面、审查面都可控 |

代价要说清楚：**插件做不出「任何它想要的布局」**，只能用协议里的组件子集。
想要更自由的外观，只能改宿主源码发版。

## 3. 声明方式

能力声明里新增可选的 `ui` 段：

```json
{
  "target": { "id": "my-panel" },
  "ui": [
    {
      "id": "main",
      "title": "我的面板",
      "slot": "composer_dock",
      "refreshMs": 30000,
      "impl": { "kind": "script", "interpreter": "python3", "entry": "scripts/panel.py", "timeout": 10 }
    }
  ],
  "tools": []
}
```

| 字段 | 说明 |
|---|---|
| `id` | 面板标识（插件内唯一） |
| `title` | 标题，显示在面板头部 |
| `slot` | 放在哪。`composer_dock`（缺省）= 输入区胶囊浮层；`page` = 自定义页面「插件面板」；其它取值保留但暂不渲染（详见 §5.1） |
| `refreshMs` | 宿主轮询间隔；`0` 表示只在打开页面时拉一次。下限 5000，防抖 |
| `impl` | 与工具/钩子同一套 `script` / `mcp` / `static` 三选一 |

## 4. 渲染契约

### 4.1 宿主 → 插件

脚本从 **stdin** 读到一次请求 JSON：

```json
{ "action": "render", "panel": "main" }
```

点击某个带 `action` 的按钮时：

```json
{ "action": "press", "panel": "main", "id": "refresh", "data": { "k": "v" } }
```

### 4.2 插件 → 宿主

stdout 输出一棵组件树（节点数组，顺序即上下顺序，**没有自由定位**）：

```json
{
  "title": "我的面板",
  "nodes": [
    { "type": "text",   "text": "DeepSeek 余额", "style": "label" },
    { "type": "value",  "text": "¥ 12.34",       "tone": "ok" },
    { "type": "progress", "value": 0.62, "text": "本月已用 62%" },
    { "type": "chips",  "items": [ { "text": "余额充足" }, { "text": "峰时" } ] },
    { "type": "row",    "items": [
      { "type": "button", "id": "refresh", "text": "刷新", "role": "primary" },
      { "type": "button", "id": "open",    "text": "去充值", "role": "link", "url": "https://platform.deepseek.com/top_up" }
    ] }
  ]
}
```

### 4.3 组件子集（v2：在 v1 的 7 种之上加 `table` 与 `image`）

| type | 必需字段 | 可选字段 | 原生映射 |
|---|---|---|---|
| `text` | `text` | `style`(label/body/hint) | TextView |
| `value` | `text` | `tone`(default/ok/warn/danger) | TextView（大字 + 语义色） |
| `progress` | `value`(0~1) | `text` | 细进度条 + 说明文字 |
| `chips` | `items[]` | — | 一排小胶囊（复用现有玻璃胶囊样式） |
| `row` | `items[]` | — | 横向 LinearLayout（最多 3 个按钮） |
| `button` | `id`、`text` | `role`(primary/plain/link)、`url` | MaterialButton；`link` 走浏览器打开 |
| `divider` | — | — | 1dp 分隔线 |
| `table` | `columns[]` | `rows[][]` | 表头一行 + 数据行，每行等分宽度 |
| `image` | `path` | `caption` | Bitmap 显示（路径必须在插件根内） |

**未知 type 一律渲染成 `text` 顶替（把 `text` 字段原样显示）**，不抛异常、不空白面板 ——
这是协议演进期的兼容底线。

#### table 的容量与补齐

| 限制 | 值 | 原因 |
|---|---|---|
| 列数 | 最多 6（`MAX_COLUMNS`） | 窄条面板里超过 6 列每格只剩几个像素，读不出来 |
| 行数 | 最多 20（`MAX_ROWS`） | 再多就该分页，而不是让面板变成长卷 |
| 单元格 | 最多 80 字符（`MAX_CELL`） | 一格塞长文本会被省略号吃掉，不如给关键字段 |

**行内格子按列数归一**：插件多给就截断、少给就补空串。前端按下标取格子，长短不齐会画歪。
没有 `columns` 的表格降级成纯文本（留一个没有表头的空壳比降级更糟）。

#### image 的安全边界

`path` **只接受插件根目录内的相对路径**。绝对路径、含 `..` 的一律在解析层丢弃；
渲染层再拼一次绝对路径并校验 `canonicalPath` 仍以插件根开头，两道关。

为什么要两道：面板数据来自插件脚本，脚本是外部输入。放行绝对路径等于让插件把
`/data/data/<pkg>/...` 下的任意文件画到界面上；放行 `http(s)` 等于给它一个
「无控制外连 + 收集 IP」的能力。两者都不接受。

WebView 读不到插件目录（沙箱不同），所以图片内容由原生转成 `data:` URL 后交给页面：
`ChatBridge.pluginPanelImage(pluginId, path)`，上限 4 MB。

#### 多页签

协议层没有「页签」组件 —— 页签就是**一行 `row` + 若干 `button`**，id 形如 `tab:xxx`。
点击回传 `press` 给插件脚本，脚本据此换一页渲染。这样面板能有上游那种多页结构，
而宿主不需要为「页签」再引入一套状态机。

## 5. 插槽与生命周期

```
插件启用 → 解析 ui 段 → 在 composer_dock 追加一张胶囊（标题 + 折叠箭头）
   ↓ 用户点开
拉一次 render（script 走 PRoot，跟工具同一条通道）→ 解析 → 渲染进浮层
   ↓ refreshMs 到点 / 用户点带 id 的按钮
重新拉 render（press 的返回也是同一种 nodes 结构）
   ↓ 插件禁用 / 卸载
移除胶囊并从浮层摘掉视图，取消定时器
```

### 5.1 三处渲染入口
    
    > 2025 更新：插槽不再只有 `composer_dock`。解析层**不再白名单过滤 slot**，任何取值都保留，
    > 由渲染入口自己筛；不认识的值也不会丢面板，会落到自定义页面里显示。
    
    | 入口 | 取值 | 位置 | 适合放什么 |
    |---|---|---|---|
    | 聊天页输入区 | `composer_dock`（缺省值） | `chat.html` / `chat_desktop.html` 的 `#pluginPanelSlot` | 看一眼的上下文：余额、今日待办、当前模型 |
    | 自定义页面 | `page` | 自动生成的「插件面板」页（`filesDir/pages/_plugin_panels/`） | 一整屏的信息：体检表、看板、统计 |
    | 其它任意取值 | 例如 `chat_header` | 暂不渲染，但**面板数据仍可取**，聚合页会按 slot 标注出来 | 为将来的插槽预留 |
    
    聊天页只画 `slot` 为空或等于 `composer_dock` 的面板 —— 同一份数据不该在两处各跑一遍脚本。
    
    #### 自定义页面入口（`slot: "page"`）
    
    聚合页是宿主内置的一份 HTML（`assets/pages/plugin-panels.html`），首次用到时复制到
    `filesDir/pages/_plugin_panels/index.html`，之后就是普通自定义页面：用户可以直接改样式。
    
    - **生成时机**：打开扩展菜单 / 打开「自定义页面」列表时幂等确保存在（不是启动时，避免用户删了又被写回来）；
    - **数据来源**：页面桥 `window.AppBridge` 新增三个方法（见下）；
    - **一个卡片一块面板**，卡头写着面板标题 + 插槽名 + 插件名，点击按钮回插件重取一次数据。
    
    ```js
    AppBridge.plugins()                                  // { plugins: [{id,name,version,toolCount,panelCount}] }
    AppBridge.pluginPanels()                             // { panels: [{pluginId,pluginName,id,title,slot,refreshMs,isPage}] }
    AppBridge.pluginPanelJson(pluginId, panelId, btnId)  // { title, nodes:[...] } 或 { error }
    ```
    
    三个方法与聊天页的 `ChatBridge.pluginPanelList` / `pluginPanelJson` **同构**（字段名一致），
    页面与聊天页可以共用同一段渲染代码；都只回已启用插件的面板，与工具、钩子同一道授权门控。
    
    ### 5.1.1 原生页面仍然没有插槽（当前限制）

面板的渲染链路是 **插件声明 → 原生桥 `ChatBridge.pluginPanelJson` → 前端 JS 画 DOM**，
因此插槽必须存在于一个**用 HTML 写的页面**里。当前已接的只有两处：

| 页面 | 文件 | 插槽位置 |
|---|---|---|
| 聊天页（手机） | `assets/chat.html` | 输入区浮层的 `#pluginPanelSlot` |
| 聊天页（桌面） | `assets/chat_desktop.html` | 同上 |

**原生页面（插件页 / 技能页 / MCP 页 / 待办页 …）目前没有插槽**，因为它们是 XML + Fragment，
没有 JS 环境。要让原生页面也显示面板，需要两步：

1. 用已经写好的 `PluginPanelRenderer`（`PluginUiPanel` → 原生 View）把组件树画出来；
2. 在目标页面布局里放一个容器 `ViewGroup`，用 `PluginManager.loadPanel(pluginId, panelId)` 取数据后挂上去。

渲染器本身不依赖 WebView，也不依赖聊天页，任何 `ViewGroup` 都能用；缺的只是「在哪儿放容器」
和「什么时候刷新」这两个页面级决定。

### 5.2 为什么目前不往所有页面挂

面板承载的是「输入区上下文」（余额、今日待办、当前模型这类看一眼的信息），
放在聊天输入框上方最贴合它的用途；设置类页面挂一块业务面板反而像广告位。
真要扩，建议按**声明式插槽**扩，而不是「所有页面自动出现」：

```jsonc
"ui": [{ "id": "main", "slot": "composer_dock" }]   // 现有唯一取值
// 规划中的取值（尚未实现，写别的值当前会被静默忽略）
//  "chat_header"  → 聊天页顶部一条
//  "native_top"   → 原生页面顶部（需接原生渲染器）
```

约束（与任务/目标卡的既有约定一致）：

- 面板高度**不超过 5 行内容高度**，超出内部滚动（复用任务列表的滚动条样式）；
- 一张面板占浮层里的一个位置，不改变输入区与其它胶囊的间距（`--dock-gap` / `--dock-inset`）；
- 渲染失败（脚本超时 / JSON 非法 / 组件树为空）→ 显示一行 `text` 级错误提示，**不影响**主界面；
- 面板只在**插件已启用**时存在，与钩子同一道授权门控。

## 6. 安全边界

| 风险 | 处置 |
|---|---|
| 面板诱导用户点击危险操作 | 按钮只有两种出口：回传给插件（`press`）或打开外链（`link`）；**不能**直接触发工具调用 |
| 渲染恶意/超长文本 | `text` 长度截断到 2000 字符，`chips` / `row` 的条目数截断到 8 / 3 |
| 频繁刷新耗电 | `refreshMs` 下限 5000ms，且面板折叠时不轮询 |
| 渲染把宿主卡死 | 渲染在主线程外的解析阶段完成，只把最终 View 树在主线程挂载；单次节点数上限 50 |

## 7. 实施顺序（待办 #141cf077 / #68581386）

1. 解析层：`PluginCapability.ui` + `PluginUiSpec`（纯数据，可单测）
2. 渲染层：`PluginPanelRenderer`（JSON → View），未知组件降级、截断规则
3. 插槽层：`composer_dock` 接入一张胶囊 + 展开浮层，复用现有玻璃样式
4. 刷新层：轮询 / press 回调，禁用时取消定时器
5. 示例插件：`examples/plugins/hello-panel/`（static 实现，无需脚本即可跑通链路）
6. 测试：协议解析、未知组件降级、截断、禁用后摘除

## 8. 明确不做

- 自由定位 / 自定义样式表 / 任意 Android 视图；
- 面板内直接触发工具调用（要跑逻辑就走 `press` 回到插件脚本，由脚本决定）；
- 往会话气泡里插内容（那属于「改写会话」，是宿主改写，见 `docs/plugin-system.md` §10）；
- 在原生 Fragment 页面（插件页 / 技能页 / 待办页 …）挂面板：那是 XML 页面，没有 JS 环境；
  要挂得另接 `PluginPanelRenderer` + 容器，属于宿主发版级改动（自定义页面这一条已经通了）。

## 9. 已完成 / 未完成（截至当前提交）

| 项 | 状态 | 位置 |
|---|---|---|
| `ui` 段解析（`PluginUiSpec`） | ✅ 完成 | `PluginManifest.kt` |
| 协议数据模型 + 解析器（截断/降级/外链过滤） | ✅ 完成 | `PluginUiModel.kt` |
| 解析层单测（10 例） | ✅ 完成 | `PluginUiParserTest.kt` |
| 插件页展示面板数量 | ✅ 完成 | `PluginManagementFragment.kt`（按插槽分「输入区 / 自定义页面」两行） |
| `page` 插槽 + 聚合页 | ✅ 完成 | `assets/pages/plugin-panels.html`、`CustomPage.ensurePluginPanelsPage` |
| 页面桥插件接口 | ✅ 完成 | `CustomPageFragment.PageBridge`（plugins / pluginPanels / pluginPanelJson） |
| 插槽解析不再白名单 | ✅ 完成 | `PluginManifest.kt`（`PluginSlotTest` 5 例） |
| 原生渲染器（JSON → View） | ✅ 完成 | `PluginPanelRenderer.kt`（单节点失败跳过、外链分流） |
| 输入区插槽 + 轮询 | ✅ 完成 | `chat.html` / `chat_desktop.html` 的 `#pluginPanelSlot`；折叠不轮询、展开现拉 |
| 原生桥 | ✅ 完成 | `ChatBridge.pluginPanelList` / `pluginPanelJson`（同步入口 8 秒超时） |
| 渲染桥（模型转协议 JSON） | ✅ 完成 | `ChatBridge.pluginPanel` + `uiNodeToJson` |
| 渲染层契约测试（4 例） | ✅ 完成 | `PluginPanelRendererContractTest.kt` |

## 10. 从零写一个面板插件

最小骨架照 §13 的清单搭即可，四步：

1. `package.json` 只声明 `dsh.bundle.patch` 指向补丁文件；
2. `cordis.patch.yml` 写空列表 `[]`（不注册 dsh 模块时宿主仍认它是合法包）；
3. `plugins/<id>.json` 写能力声明：`target.id` + `ui[]`（`slot` / `impl` / `output`）；
4. `impl` 先用 `static` 把面板跑通，要动态数据再换 `script`：

```json
"impl": { "kind": "script", "interpreter": "python3", "entry": "scripts/panel.py", "timeout": 10 }
```

验证要点：未知组件必须降级成纯文本（不能空白）、外链只走 `role: link` 的按钮。

---

## 11. 宿主实现索引（改代码时看这里）

| 阶段 | 代码 | 职责 |
|---|---|---|
| 声明解析 | `PluginManifest.kt` 的 `PluginUiSpec` | 读 `ui[]`，过滤未知 slot，夹 `refreshMs` |
| 生命周期收集 | `PluginManager.collectPanels` | 启用时收集、禁用/卸载时清空 |
| 取数通道 | `PluginExecutor.renderPanel`（suspend） | script / mcp / static 三种，失败返回 null |
| 数据封装 | `PluginManager.loadPanel` | 定位插件根目录 + 解析重载 + 调用解析器 |
| 协议解析 | `PluginUiParser`（`PluginUiModel.kt`） | 截断、降级、外链过滤、数值夹取 |
| 原生渲染 | `PluginPanelRenderer.kt` | `PluginUiPanel` → 原生 View，单节点失败跳过 |
| 协议转 JSON | `ChatBridge.pluginPanel` / `uiNodeToJson` | 给前端用的协议 JSON |
| 同步桥 | `ChatBridge.pluginPanelJson` | `@JavascriptInterface`，8 秒超时 |
| 清单桥 | `ChatBridge.pluginPanelList` | 只回「有哪些面板」，不回内容 |
| 前端插槽 | `chat.html` / `chat_desktop.html` 的 `#pluginPanelSlot` | 胶囊外壳、展开拉数据、轮询、点击回传 |

**最容易踩的坑**（已发生过的）：

1. `renderPanel` 内部有 `McpClient.callTool`（suspend），所以它**必须是 suspend 函数**；
   WebView 的 `@JavascriptInterface` 不能挂起，所以另开了 `pluginPanelJson` 用 `runBlocking` + 超时兜底。
2. `PluginManager` 需要 `Toolbox` 才能挂钩子；不传的话钩子静默跳过（面板不受影响）。
3. 前端解析失败时**只显示一行错误**，不要把异常抛到主流程 —— 面板坏了不能影响聊天。

## 12. 测试覆盖

| 文件 | 锁什么 |
|---|---|
| `PluginUiParserTest` | 解析、未知组件降级、坏 JSON、截断、外链过滤、数值夹取（10 例） |
| `PluginPanelRendererContractTest` | 单节点失败跳过、外链与 press 分流、面板随插件禁用消失、取数失败返回空 |
| `PluginAlignmentTest` | 钩子不绕过授权、启用弹窗有风险提示、详情页展示拦截范围 |
| `PluginHookDecisionTest` | allow/deny/rewrite 解析、混日志容错、坏输出放行 |

---

## 13. 手把手：从零写一个能显示余额的面板

以「查 DeepSeek 余额」为例，完整三步。

### 13.1 目录

```
filesDir/plugins/my-balance/
  package.json
  cordis.patch.yml
  plugins/my-balance.json
  scripts/panel.py
```

### 13.2 `package.json`

```json
{
  "name": "@me/my-balance",
  "version": "1.0.0",
  "license": "MIT",
  "dsh": { "bundle": { "patch": "./cordis.patch.yml" } }
}
```

### 13.3 `cordis.patch.yml`

```yaml
[]      # 本插件不注册 dsh 模块，能力全部由能力声明描述
```

> 没有模块条目时宿主仍会把目录识别为合法 dsh 包，能力声明照常生效。

### 13.4 `plugins/my-balance.json`

```json
{
  "target": { "id": "my-balance" },
  "ui": [{
    "id": "main",
    "title": "DeepSeek 余额",
    "slot": "composer_dock",
    "refreshMs": 60000,
    "impl": { "kind": "script", "interpreter": "python3", "entry": "scripts/panel.py", "timeout": 10 }
  }]
}
```

### 13.5 `scripts/panel.py`

```python
import json, os, sys, urllib.request

KEY = os.environ.get("DEEPSEEK_API_KEY", "")

def render():
    if not KEY:
        return {"title": "DeepSeek 余额", "nodes": [
            {"type": "text", "text": "未配置 DEEPSEEK_API_KEY", "style": "hint"}]}
    try:
        req = urllib.request.Request(
            "https://api.deepseek.com/user/balance",
            headers={"Authorization": "Bearer " + KEY})
        with urllib.request.urlopen(req, timeout=8) as r:
            data = json.loads(r.read().decode())
        total = data["balance_infos"][0]["total_balance"]
        return {"title": "DeepSeek 余额", "nodes": [
            {"type": "value", "text": "¥" + str(total), "tone": "ok"},
            {"type": "text", "text": "每分钟自动刷新", "style": "hint"},
            {"type": "row", "items": [
                {"type": "button", "id": "refresh", "text": "刷新", "role": "primary"}]}]}
    except Exception as e:
        # 面板里显示错误，不要非零退出（非零退出在宿主侧只会变成「取数失败」）
        return {"title": "DeepSeek 余额", "nodes": [
            {"type": "text", "text": "取数失败：" + str(e)[:120], "style": "hint"}]}

try:
    json.load(sys.stdin)          # 请求体（render / press），这里不需要内容但要读掉 stdin
except Exception:
    pass
print(json.dumps(render(), ensure_ascii=False))
```

### 13.6 让它生效

1. 把目录放进 `filesDir/plugins/`（或用插件页「导入」）；
2. 调 `reload_plugins`，或点插件页「重扫」；
3. 插件页里**手动启用**（模型不能自己启用）；
4. 打开聊天页，输入框上方出现「DeepSeek 余额」胶囊，点开即见。

### 13.7 看不到面板时按顺序排查

| 现象 | 先查 |
|---|---|
| 插件页里没有这个插件 | 目录在 `filesDir/plugins/` 下？有 `package.json` 或 `plugins/*.json`？ |
| 插件在，但没有面板 | 启用了？`ui[].slot` 是不是写的 `composer_dock`？ |
| 胶囊出现，展开是空白 | `nodes` 为空；检查脚本 stdout 是不是合法 JSON |
| 展开显示「取数失败」 | 脚本路径、解释器、超时；日志 `adb logcat -s PLUGIN` |
| 显示「超时」 | 脚本超过 8 秒（同步桥上限）；把 `timeout` 调小或改成分批取数 |
| 面板几点几秒才出现 | 正常：展开才拉数据，折叠不请求 |
