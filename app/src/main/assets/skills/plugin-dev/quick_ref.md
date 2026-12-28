# 插件开发速查（v3）

## 最小可用插件（三个文件）

```
filesDir/plugins/demo/
  package.json          {"name":"@me/demo","version":"1.0.0"}
  cordis.patch.yml      - id: demo\n  name: '@me/demo'
  plugins/demo.json     {"target":{"id":"demo"},"tools":[...]}
  scripts/hi.sh         echo "hello $1"
```

## 工具 declaration

```json
{"name":"demo_hi","description":"打招呼。用户说「问好」时用。",
 "parameters":{"who":{"type":"string","required":true,"description":"名字"}},
 "impl":{"kind":"script","interpreter":"bash","entry":"scripts/hi.sh","timeout":30}}
```

| impl.kind | 必填 | 取参 |
|---|---|---|
| script | entry/interpreter/timeout | bash `$1` / python `sys.argv[1:]` / node `process.argv.slice(2)`（都是 `cd 插件根` 后按路径执行） |
| mcp | server/tool | —— |
| static | output（`{参数}` 占位） | —— |

按参数**声明顺序**传，可选参数没给传空串。

## provides（系统能力）

| key | 风险 | 逐插件授权 |
|---|---|---|
| fs | HIGH | 否 |
| shell | CRITICAL | 是 |
| subprocess | CRITICAL | 是 |
| llm | CRITICAL | 是 |

RPC：stdin 收 JSON → stdout 必须打 `{"ok":true,"result":{...}}` 或 `{"ok":false,"error":"..."}`。
失败**不回落**本地实现。

## 钩子

```json
{"hooks":[{"stage":"before_call","tools":["run_bash"],
  "impl":{"kind":"script","entry":"scripts/g.py","interpreter":"python3","timeout":10}}]}
```

输出三选一：`allow` / `rewrite+arguments` / `deny+reason`。
只支持 `before_call`；`tools` 写 `*` 表示全部；解析失败一律 allow。

## 插件前端 bundle（client.js）

> 最快的写法：`scaffold <id> client` 直接生成一份**默认收起 + ctx.store** 的前端骨架，改样式即可。

三个槽位：

| 槽位 | 手机上落在哪 |
|---|---|
| `shell.overlay` | 透明绝对层，`pointer-events:none` |
| `sidebar.footer.action` | 右侧竖轨（手机没侧栏） |
| `conversation.session.header.utilities` | 消息区右上角 |

```js
window.__ModuleLoader__.load({
  id: "my-plugin",                 // ≠ 包名，注意
  factory: (require) => {
    const h = require("react").createElement
    const exports = {}
    exports.apply = (ctx) => {
      ctx.slots.inject("shell.overlay", () => ctx.slots.register(
        { name: "shell.overlay", id: "mine", order: 10 },
        () => h("div", { className: "my-panel" }, "hi"),
      ))
    }
    return exports
  },
})
```

**显隐自己管** —— 宿主不开不管，但**默认收起 + 记住选择**：

```js
let ui = { open: false }                     // 默认收起；手机上一进场就压满屏是干扰
const setUI = (patch) => {
  Object.assign(ui, patch)
  if (uiStore && 'open' in patch) uiStore.set('open', ui.open)   // 记住用户的选择
}
// apply(ctx) 里第一件事：uiStore = ctx.store || null；再读回上次的 open
```

`ctx.store`：按插件隔离的持久化 KV（`get/set/remove`，还有一条 `hook(key, initial)`
直接当 useState 用）。**恢复要在槽位注册之前**，否则会闪一下默认态。

## 面板组件（只有这些）


`text` / `value` / `progress` / `chips` / `row` / `table` / `image` / `button` / `divider`

输出：`{"title":"...","nodes":[...]}`。不能自定义样式或绝对定位。

## 排障四步

1. 插件没出现 → `package.json` 合法吗、在 `filesDir/plugins/` 下吗
2. 出现但调不到 → `target.id` 在 `cordis.patch.yml` 里吗、模块 `disabled` 了吗
3. 状态 PENDING → `missing[]` 列的就是宿主没有的能力键
4. 报「需要用户授权」→ 高危键要在插件详情页单独授权
