# 自定义页面开发（v3）

> 目标：读完就能写出**能打开、不被系统栏压住、桥能调通**的页面。
>
> 页面不是插件：插件贡献工具与面板，自定义页面贡献**整页 HTML**。
> 本版 **v3.1**：逐条对着源码核过（`CustomPage.kt` / `CustomPageFragment.kt` /
> `dsh_client_host.js`）并实测跑通。相对 v3 的修正 ——
>
> - 桥是 **11 个**接口，不是 9 个（补 `disabledSlots` / `setSlotEnabled`）；
> - 槽位**不再需要手写挂载代码**，宿主在 `onPageFinished` 自动 boot；
> - 槽位默认**不是**透明的，`pointer-events:none` 得自己写；
> - `plugins()` 里没有 `hasClient`（它在 `clientBundles()`）；`visible` 只管扩展菜单。

## 0. 什么时候用

| 你要的 | 用什么 |
|---|---|
| 自由排版的整页（看板 / 打卡 / 计算器 / 说明书） | **自定义页面**（本文） |
| 一个能被模型调用的动作 | 插件 `tools[]`，见 plugin-dev |
| 往聊天页塞一小块组件 | 插件 `ui[]`，页面做不到 |
| 承载插件的浏览器端界面 | 自定义页面里放一个 `data-dsh-slot` 容器即可（宿主自动挂载，见 §4） |

## 1. 硬约束：只能是 HTML

页面容器是 WebView，只认网页。
放 `.xml` 进去不会变成原生界面，只会白屏。
入口扩展名不在 `html / htm / xhtml / svg` 里的目录**不会出现在列表里**。

## 2. 目录与清单

```
filesDir/pages/<页面id>/
  page.json    可选：{title, description, entry, visible}
  index.html   必需：页面本体
  app.js       可选：同目录内可加载
```

**id 规则**：字母/数字/下划线/短横，≤48；不能以点开头；不能含 `/` 或 `..`。

| page.json 字段 | 作用 | 缺省 |
|---|---|---|
| `title` | 列表与标题栏名字 | 目录名 |
| `description` | 列表里一句话说明 | 空 |
| `entry` | 入口文件（相对目录） | `index.html` |
| `visible` | 是否在**扩展菜单**里显示 | `true` |
| `pluginId` | 由哪个插件贡献（空 = 自己写的）；列表页会标注来源 | 空 |

`entry` 里写 `..` 会被强制改回 `index.html`（防越界）。

⚠️ `visible: false` **只隐藏扩展菜单入口**，「扩展 → 自定义页面」管理列表里始终可见 ——
否则关掉之后就再也没法点进去、也没法删掉。这是刻意的。

**建页面不需要重启、不需要授权** —— 写文件即生效。
宿主只对一个内建页做自动生成：`dsh-purge-community-ui`（插件界面，从 assets 复制）。目录在、html 不在 = 用户主动停用，不会重建；磁盘上的内容与 `page.json` 里记的 `builtinHash` 不一致 = 用户改过，不覆盖。

## 3. 安全区：这一条不做就一定是坏的

宿主是**沉浸式**的：页面画到状态栏与导航条底下，底色连续才好看。
所以页面必须自己让开刘海与手势条。

### ⚠️ 不要用 `env(safe-area-inset-*)`

**Android 的 WebView 不提供这套 env**（那是 iOS Safari 的东西）。写了等于恒为 0，
表现就是「顶部被状态栏压住、底部被手势条挡住」。旧版文档这条是错的。

### 正确做法：问宿主要真实避让量

```js
// 单位是 px（物理像素），要按 devicePixelRatio 折成 CSS px
function paintSafeArea(v) {
  var dpr = window.devicePixelRatio || 1;
  var app = document.getElementById('app');
  if (!app) return;
  var px = function (n) { return (Math.round((n / dpr) * 2) / 2) + 'px'; };
  app.style.paddingTop = px(v.top || 0);
  app.style.paddingBottom = px(v.bottom || 0);
  app.style.paddingLeft = px(v.left || 0);
  app.style.paddingRight = px(v.right || 0);
  app.style.boxSizing = 'border-box';
  app.style.height = '100%';
}

// ① 首帧主动问一次（可能还没派发，拿到的可能是 0）
var raw = AppBridge.safeArea();
paintSafeArea(JSON.parse(raw));

// ② 宿主在 inset 真正派发后会推过来 —— 这一条才是准的
window.__dshSafeArea = function (json) {
  paintSafeArea(typeof json === 'string' ? JSON.parse(json) : json);
};
```

**两条都要接**。只做 ① 会在「页面问得太早」时拿到全 0，看起来完全没避让。

### 返回值里的 `source` 是排障金钥匙

`safeArea()` 除了四个边，还带一个 `source`：

| `source` | 含义 |
|---|---|
| `insets` | 走的是真实 `rootWindowInsets`（正常） |
| `res` | inset 全是 0，退回了系统资源里的 `status_bar_height` / `navigation_bar_height` |
| `none` | 两条路都拿不到（视图还没 attach），按 0 处理 |

宿主的 `rootWindowInsets` 经常全 0 —— Activity 自己消费过 `systemBars`，子视图再问就是 0，
而「全 0」和「真没系统栏」在页面上长得一模一样。所以宿主加了资源兜底：
**看到 `source: "res"` 说明走了兜底值，功能正常，不用查**。

### 插件画 `position: fixed` 时还要多一步

`fixed` 的包含块默认是**视口**，不是父元素 —— 所以给容器加 padding 对它完全无效，
它会贴到屏幕最上沿压住状态栏。

让祖先成为包含块（任一条件即可，实用组合）：

```css
#app { position: relative; contain: paint; transform: translateZ(0); }
.slot-box { position: relative; overflow: auto; }
```

这样 `fixed` 子元素才相对容器定位，容器的 padding 才管得到。

## 4. 桥：window.AppBridge

**全部同步返回字符串**（JSON 自己 `JSON.parse`）。

| 方法 | 作用 |
|---|---|
| `info()` | `{pageId, title, sdk, bridge:[...]}` |
| `safeArea()` | `{top, bottom, left, right, source}`，单位 px |
| `tool(name, argsJson)` | 调白名单内的只读工具 |
| `plugins()` | 已启用插件清单：`id / name / version / description / toolCount / panelCount` |
| `pluginPanels()` | 全部面板清单（含所属插件名） |
| `pluginPanelJson(pluginId, panelId, buttonId)` | 拉一块面板的内容 |
| `clientBundles()` | 前端清单：`id / name / hasClient / file / bytes`（**`hasClient` 在这里**） |
| `clientBundleCode(pluginId)` | 该插件前端 bundle 的源码，`{code}` 或 `{error}` |
| `dshClientHost()` | 宿主垫片源码（迷你 React + 模块加载器 + 槽位） |
| `disabledSlots()` | 被用户关掉的界面入口：`{keys:["插件id|槽位名|入口id"]}` |
| `setSlotEnabled(pluginId, slot, entryId, enabled)` | 写入口显隐，回 `{ok, changed}` |

**一共 11 个**，与 `info().bridge` 数组完全一致 —— 页面可以拿这个数组做能力探测，缺哪个就降级哪个。
`sdk` 当前是 `1`，但**判断接口在不在看 `info().bridge`，别猜版本号**。

### 承载插件自带的界面：一个 div 就够

**宿主已经替你把挂载做完了。** 页面 `onPageFinished` 之后，宿主执行 `PLUGIN_HOST_JS`：
先看页面里有没有 `[data-dsh-slot]`，**没有就直接 return（零成本，老页面完全不受影响）**；
有就加载垫片并调 `DshUiHost.bootAll()` —— 一键完成「声明槽位 → 拉禁用集合 → 逐个 boot → 重铺」，
同时挂上 `window.__dshReload` 供插件启停时重铺。

所以页面只需要写容器：

```html
<div data-dsh-slot="shell.overlay"></div>
```

### ⚠️ 槽位默认**不是**透明的

垫片只给每条组件套一个 `.dsh-slot-cell` 包装层，**一行 CSS 都不注入**。
整屏浮层必须自己写成透传层，否则它会盖住页面所有可点击内容（表现：整页点不动）。

```css
/* chat.html 用的就是这三行。不写 = 页面点不动。 */
[data-dsh-slot="shell.overlay"],
[data-dsh-slot="shell.overlay"] > .dsh-slot-cell { pointer-events: none; }
[data-dsh-slot="shell.overlay"] > .dsh-slot-cell > * { pointer-events: auto; }
```

渲染完垫片会给容器打标记，可据此给用户提示：

| 属性 | 含义 |
|---|---|
| `data-dsh-empty="1"` | 这个槽位没有组件（或全被用户关掉） |
| `data-dsh-hidden="N"` | 注册了 N 个但全被关掉 |

### 槽位名是自由字符串

「只有三个槽位」是**插件侧**的约定，不是宿主限制 —— 实测 `data-dsh-slot="my.own.slot"`
也能正常挂载。但插件只会往它自己 `register` 的那三处投递：

`shell.overlay`（整屏浮层）/ `sidebar.footer.action`（右侧竖轨，手机没有侧栏）/
`conversation.session.header.utilities`（会话头部）

### 什么时候才需要手写挂载

只有一种：你要**控制挂载时机**（比如用户点了按钮才挂）。下面这套与宿主的自动挂载是**幂等**的
（`bootClient` 有 `applied.has(id)` 保护），两边都跑也安全：

```js
var shim = AppBridge.dshClientHost();          // 成功是源码原文，失败是 {"error":...}
var probe = null; try { probe = JSON.parse(shim); } catch (e) { probe = null; }
if (!(probe && probe.error)) {
  var s = document.createElement("script"); s.text = shim; document.head.appendChild(s);
}

document.querySelectorAll("[data-dsh-slot]").forEach(function (el) {
  DshUiHost.declareSlot(el.getAttribute("data-dsh-slot"));   // 必须早于 bootClient
});

var list = JSON.parse(AppBridge.clientBundles()).bundles;
list.filter(function (b) { return b.hasClient; }).forEach(function (b) {
  var pay = JSON.parse(AppBridge.clientBundleCode(b.id));
  if (pay.error) return;
  注入(pay.code);                          // __ModuleLoader__.load 在此注册
  var ids = DshUiHost.modules();           // 注册 id 可能 ≠ 插件 id
  var target = ids.indexOf(b.id) >= 0 ? b.id : ids[0];
  if (target) DshUiHost.bootClient(target);
});
DshUiHost.refresh();
```

**显隐不归页面管**：槽位只是容器，插件自己用 state 控制开关；
用户关掉哪些入口的权威副本在宿主偏好里（`disabledSlots()` / `setSlotEnabled()`），页面碰不到也不用碰。


### 能调的工具（白名单，只读）

```
// get_current_time / list_todos / list_plugins / get_goal / mind_search / read_file / glob / grep
```

（这一行是**给测试读的**：`PageBridgeToolWhitelistTest` 逐行扫 `//` 开头、含 ` / ` 的行，与
`CustomPageFragment.ALLOWED_TOOLS` 比对。改白名单必须同时改这一行，否则测试会红 —— 故意的。）

不在名单里直接回 `{"error":"该工具不允许从自定义页面调用: xxx"}`。
**没有**写文件 / 跑命令 / 联网 / 调任意工具的口子 —— 页面是不可信内容，这是刻意的。

### 超时 8 秒

`tool` 与 `pluginPanelJson` 都是同步阻塞入口，8 秒取不到回超时错误。
别在页面里串行拉十个面板 —— 要么并发发起，要么只拉需要的。

## 5. 渲染插件面板（和 §4 是两套东西，别混）

| | 是什么 | 谁画 | 用什么拿 |
|---|---|---|---|
| **面板** | 插件用**声明**贡献的数据节点 | 页面自己画 | `pluginPanelJson()` |
| **界面** | 插件**真正的前端 bundle**（React 组件树） | 插件的代码画 | `data-dsh-slot` + 宿主自动挂载 |

有的插件只有面板、有的只有前端、有的都有。

`pluginPanelJson` 返回 `{title, nodes:[...]}`，组件只有这 9 种：

| type | 字段 |
|---|---|
| `text` | `text`, `style` |
| `value` | `text`, `tone` |
| `progress` | `value`(0~1), `text` |
| `chips` | `items`（字符串数组） |
| `row` | `items`（button 数组） |
| `table` | `columns`, `rows`（二维数组） |
| `image` | `path`（插件内相对路径）, `caption` |
| `button` | `id`, `text`, `role`, `url`（只放行 http/https） |
| `divider` | —— |

点按钮：把它的 `id` 作为 `buttonId` 传回 `pluginPanelJson`，面板重算返回新内容。

## 6. 常见坑

| 现象 | 原因 |
|---|---|
| 列表里没有这一页 | 目录名非法 / 没 index.html / 入口不是 html 系 |
| 打开白屏 | `entry` 指向的文件不存在 |
| 顶部被状态栏盖住 | 没接 `safeArea()` + `__dshSafeArea`（**不是** env） |
| 插件浮窗压住系统栏 | 祖先没建立 `fixed` 包含块（`contain:paint` + `transform`） |
| 插件界面整个不出现 | `clientBundles()` 里 `hasClient` 是 false → 这个包没前端文件 |
| 插件界面出现但**整页点不动** | 槽位没写 `pointer-events:none`（垫片只加 `.dsh-slot-cell`，一行 CSS 都不注入） |
| 插件按钮点了没反应 | 槽位容器被外层 `display:none` 包着 —— 显隐该由插件自己管 |
| 插件面板位置偏到屏外 | 它用 `window.innerWidth` 算坐标，而 `fixed` 的包含块是槽位框 |
| 插件面板颜色和主题不符 | 没桥接 `--dsw-alias-*` 变量（见 plugin-dev §10.5） |
| 点链接没反应 | 页面内跳转一律被宿主拦下，这是设定 |
| 同目录 CSS/JS 加载不到 | 只放行页面目录内的 `file://` |
| `AppBridge is undefined` | 在桌面浏览器打开了，先判空 |
| 桥永远是 undefined | 桥名写错了 —— 宿主注册的是 `AppBridge` |
| 改完没变化 | 返回列表再点进去 |
| 中文乱码 | 没写 `<meta charset="utf-8">` |

## 7. 一定要做的判空

```js
var bridge = window.AppBridge;
if (!bridge || typeof bridge.tool !== 'function') {
  document.body.innerHTML = '<p>当前不在 App 内，这个页面没有数据。</p>';
}
```

页面文件可能被复制到电脑上直接打开，不判空就是一片红字。

## 8. 参考实现

宿主自带 `app/src/main/assets/pages/plugin-ui.html`（运行时落在 `filesDir/pages/dsh-purge-community-ui/index.html`）。
它演示了：安全区双向接法、跑插件前端 bundle、槽位声明、错误兜底、排障信息上页面。

## 9. 验收清单

1. 页面出现在「扩展 → 自定义页面」里；
2. 打开后顶部不被状态栏挡、底部不被手势条压；
3. 每个 `AppBridge.*` 调用都判了空；
4. 桥返回的错误有兜底展示（不要整页空白）；
5. 页面里有插件 `fixed` 元素时，祖先建立了包含块；
6. `shell.overlay` 槽位写了 `pointer-events:none` 那三行 CSS（不写 = 整页点不动）；
7. 桌面浏览器直接打开不报错。
