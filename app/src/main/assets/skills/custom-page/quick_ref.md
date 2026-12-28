# 自定义页面速查（v3）

## 三个文件

```
filesDir/pages/<id>/
  page.json    {"title":"看板","description":"一句话"}   ← 可选
  index.html   ← 必需
  app.js       ← 可选，同目录内
```

id：字母/数字/_/-，≤48，不以点开头，不含 `/` 与 `..`。写文件即生效，不用重启。

## 安全区（不做一定坏）

**Android WebView 没有 `env(safe-area-inset-*)`**，写了恒为 0。

```js
// ① 首帧问
paint(JSON.parse(AppBridge.safeArea()));   // {top,bottom,left,right} 单位 px
// ② 宿主推（这条才准）
window.__dshSafeArea = function (j) { paint(typeof j === 'string' ? JSON.parse(j) : j); };
// 折算
app.style.paddingTop = (v.top / (window.devicePixelRatio || 1)) + 'px';
```

返回还带 `source`：`insets`（真值）/ `res`（退回系统资源兜底，正常）/ `none`（拿不到）。

插件用 `position: fixed` 时，祖先还要 `position: relative; contain: paint; transform: translateZ(0)`，
否则 fixed 的包含块是视口，父容器 padding 管不到它。

## 桥方法

| 方法 | 作用 |
|---|---|
| `info()` | 页面信息 + 支持的接口数组 |
| `safeArea()` | 系统栏避让量（px） |
| `tool(name, argsJson)` | 调白名单只读工具，8 秒超时 |
| `plugins()` | 插件清单：id / name / toolCount / panelCount |
| `pluginPanels()` | 面板清单（含所属插件名） |
| `pluginPanelJson(pid, panelId, btnId)` | 拉面板内容（9 种节点） |
| `clientBundles()` | 前端清单：id / name / **hasClient** / file / bytes |
| `clientBundleCode(id)` | 该插件前端 bundle 源码，`{code}` 或 `{error}` |
| `dshClientHost()` | 宿主垫片源码（迷你 React + 模块加载器 + 槽位） |
| `disabledSlots()` | 被用户关掉的入口：`{keys:["pid|槽位|入口id"]}` |
| `setSlotEnabled(pid, slot, entryId, on)` | 写入口显隐，`{ok, changed}` |

全部**同步返回字符串**，JSON 自己 parse。

## 插件自带界面（宿主自动挂，你只写容器）

页面 `onPageFinished` 后宿主注入 `PLUGIN_HOST_JS` → `DshUiHost.bootAll()` 一键完成挂载。
页面没有 `[data-dsh-slot]` 时直接 return，零成本。所以只需要：

```html
<div data-dsh-slot="shell.overlay"></div>
```

**槽位默认不透明** —— 垫片只加 `.dsh-slot-cell`，一行 CSS 都不注入。
整屏浮层不写这段，就会盖住页面所有可点击内容：

```css
[data-dsh-slot="shell.overlay"],
[data-dsh-slot="shell.overlay"] > .dsh-slot-cell { pointer-events: none; }
[data-dsh-slot="shell.overlay"] > .dsh-slot-cell > * { pointer-events: auto; }
```

三个槽位（插件侧约定，槽位名本身是自由字符串，任意名字都能挂）：
`shell.overlay` / `sidebar.footer.action` / `conversation.session.header.utilities`

空槽位标记：`data-dsh-empty="1"`、`data-dsh-hidden="N"`。
要控制挂载时机才手写四步（垫片 → declareSlot → bootClient → refresh），与自动挂载幂等。

**显隐不归页面管**：槽位只是容器，插件自己用 state 开关。

## 白名单工具


```
// get_current_time / list_todos / list_plugins / get_goal / mind_search / read_file / glob / grep
```

（这行被测试扫，改白名单必须同时改这里。）

## 排障

| 现象 | 原因 |
|---|---|
| 列表没这页 | id 非法 / 没 index.html / 入口非 html |
| 白屏 | entry 指向的文件不存在 |
| 压状态栏 | 没接 safeArea + __dshSafeArea（不是 env） |
| 整页点不动 | 槽位没写 `pointer-events:none` 那三行 CSS |
| 插件界面不出来 | `clientBundles()` 里 `hasClient` 是 false → 这个包没前端文件 |
| 桥 undefined | 桥名写错（宿主注册的是 AppBridge） |
| 点链接没反应 | 页面内跳转被拦，是设定 |
| 改完没变 | 返回列表再点进去 |
