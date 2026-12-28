#!/usr/bin/env python3
"""
插件脚手架：生成一个能直接跑的插件目录。

为什么要有它：手写能力声明最容易错的三处是
  1. 把 `required` 写成字符串 "true"（宿主只认 JSON 布尔）；
  2. `entry` 相对路径写错（相对于插件根目录，不是脚本所在目录）；
  3. 漏掉 package.json 里的 dsh.bundle.patch，导致宿主认不出这是 dsh 包。
模板把这些都对好了，用户只改业务逻辑。

用法（宿主按 params 声明顺序传位置参数）：
  python3 scaffold.py <plugin_id> [kind] [root]
  kind: tool | panel | hook | full（默认 tool）
  root: 插件根目录（默认 /data/user/0/com.mcp/files/plugins）

输出：成功打一行 JSON（含生成的路径清单），失败返回非零退出码。
"""

import json
import os
import re
import sys

DEFAULT_ROOT = "/data/user/0/com.mcp/files/plugins"
ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]{0,47}$")


def fail(msg: str) -> None:
    print(json.dumps({"error": msg}, ensure_ascii=False))
    sys.exit(1)


def package_json(plugin_id: str, kinds: set) -> str:
    desc = {
        "tool": "插件：提供工具",
        "panel": "插件：提供工具与输入区面板",
        "hook": "插件：提供工具与工具调用钩子",
    }
    title = " + ".join(sorted(kinds))
    return json.dumps({
        "name": "@local/" + plugin_id,
        "version": "0.1.0",
        "description": "插件：" + title,
        "license": "MIT",
        "files": ["cordis.patch.yml", "plugins/" + plugin_id + ".json"],
        "dsh": {"bundle": {"patch": "./cordis.patch.yml"}},
    }, ensure_ascii=False, indent=2)


def patch_yml() -> str:
    return (
        "# 空补丁：本插件不注册 dsh 模块，能力全部由 plugins/*.json 声明描述。\n"
        "# 保留这个文件是为了让宿主把它识别为合法的 dsh 分发包。\n"
        "[]\n"
    )


def tool_script(plugin_id: str) -> str:
    return '''#!/usr/bin/env python3
"""示例工具：把第一个参数原样回显，并在 stderr 打一行日志。"""
import sys

# 参数按声明顺序从 argv 传入：未传的可选参数是空字符串（不是缺省）
text = sys.argv[1] if len(sys.argv) > 1 else ""
if not text:
    print('{"error":"缺少参数 text"}')
    sys.exit(0)

print("echo: " + text)
'''


def panel_script() -> str:
    return '''#!/usr/bin/env python3
"""面板取数：stdin 收到 {action, panel, id?}，stdout 回 {title, nodes}。"""
import json
import sys

try:
    req = json.load(sys.stdin)
except Exception:
    req = {}

pressed = req.get("id") if req.get("action") == "press" else None
nodes = [
    {"type": "text", "text": "面板已接通", "style": "label"},
    {"type": "value", "text": "OK", "tone": "ok"},
]
if pressed:
    nodes.append({"type": "text", "text": "上次点击：" + str(pressed), "style": "hint"})
nodes.append({"type": "row", "items": [
    {"type": "button", "id": "refresh", "text": "刷新", "role": "primary"}]})

print(json.dumps({"title": "示例面板", "nodes": nodes}, ensure_ascii=False))
'''


def hook_script() -> str:
    return '''#!/usr/bin/env python3
"""工具调用钩子：stdin 收到 {tool, arguments}，stdout 回 allow / deny / rewrite。"""
import json
import sys

try:
    req = json.load(sys.stdin)
except Exception:
    print(json.dumps({"action": "allow"}))
    raise SystemExit(0)

# 默认放行；把这里换成你自己的判断。deny 的 reason 会原样回给模型。
print(json.dumps({"action": "allow"}, ensure_ascii=False))
'''


def capability(plugin_id: str, kinds: set) -> str:
    tools = [{
        "name": plugin_id.replace("-", "_") + "_echo",
        "description": "回显输入（示例工具，可改）",
        "parameters": {"text": {"type": "string", "required": True, "description": "要回显的内容"}},
        "impl": {"kind": "script", "interpreter": "python3", "entry": "scripts/tool.py", "timeout": 30},
    }]
    decl = {"target": {"id": plugin_id}, "tools": tools}
    if "panel" in kinds:
        decl["ui"] = [{
            "id": "main",
            "title": "示例面板",
            "slot": "composer_dock",
            "refreshMs": 0,
            "impl": {"kind": "script", "interpreter": "python3", "entry": "scripts/panel.py", "timeout": 10},
        }]
    if "hook" in kinds:
        decl["hooks"] = [{
            "stage": "before_call",
            "tools": ["run_bash"],
            "impl": {"kind": "script", "interpreter": "python3", "entry": "scripts/hook.py", "timeout": 5},
        }]
    return json.dumps(decl, ensure_ascii=False, indent=2)


def client_bundle(plugin_id: str) -> str:
    """浏览器端 bundle 模板。

    三条都是踩过的坑，模板直接写对，用户只改样式和内容：
      1. 默认收起（open: false）—— 手机上默认展开等于一进场就往聊天区糊一大块；
      2. ctx.store 记住用户的选择，apply 里先恢复再注册槽位（否则闪一下默认态）；
      3. fixed 的包含块是**视口**（宿主槽位不建包含块），用 innerWidth/innerHeight 算坐标是对的。
    """
    return CLIENT_TEMPLATE.replace("__ID__", plugin_id)


CLIENT_TEMPLATE = """window.__ModuleLoader__.load({
  id: '__ID__',
  factory: (require) => {
    const React = require('react')
    const h = React.createElement
    const exports = {}

    // 默认收起：用户点一下按钮才展开；他的选择由 ctx.store 记住。
    let open = false
    let store = null

    exports.inject = ['slots']

    exports.apply = (ctx) => {
      // ① 先恢复上次的选择，再注册槽位 —— 顺序反了会先渲染默认态再跳回来
      store = ctx.store || null
      if (store) {
        const saved = store.get('open', undefined)
        if (typeof saved === 'boolean') open = saved
      }

      const setOpen = (v) => {
        open = v === true
        if (store) store.set('open', open)
      }

      // ② 样式自己注入、自己撤销
      const style = document.createElement('style')
      style.textContent =
        '.demo-dock{position:fixed;right:12px;top:64px;z-index:20;width:min(320px,80vw);' +
        'background:var(--dsw-alias-bg-layer-1,#1c1c1c);color:var(--dsw-alias-label-primary,#e8e8e8);' +
        'border:1px solid var(--dsw-alias-border-l1,rgba(255,255,255,.15));border-radius:10px;padding:10px}'
      document.head.append(style)
      ctx.effect(() => () => style.remove())

      // ③ 开关按钮：注册在侧栏/头部，用户点它切换显隐
      ctx.slots.inject('sidebar.footer.action', () => ctx.slots.register(
        { name: 'sidebar.footer.action', id: '__ID__-toggle', order: 50, label: 'Demo' },
        () => h('button', { onClick: () => setOpen(!open) }, 'Demo'),
      ))

      // ④ 面板本体：只在 open 时显示，收起时 display:none（不遮挡聊天区）
      ctx.slots.inject('shell.overlay', () => ctx.slots.register(
        { name: 'shell.overlay', id: '__ID__-panel', order: 50 },
        () => h('div', { className: 'demo-dock', style: { display: open ? 'block' : 'none' } },
          h('div', null, '示例面板'),
          h('button', { onClick: () => setOpen(false) }, '收起')),
      ))
    }

    return exports
  },
})
"""


def main() -> None:
    argv = sys.argv[1:]
    if not argv or not argv[0].strip():
        fail("缺少参数 plugin_id")
    plugin_id = argv[0].strip()
    if not ID_RE.match(plugin_id):
        fail("plugin_id 只允许字母数字与短横线，且不能以点开头：" + plugin_id)

    kind = (argv[1].strip() if len(argv) > 1 and argv[1].strip() else "tool").lower()
    if kind not in ("tool", "panel", "hook", "client", "full"):
        fail("kind 只能是 tool / panel / hook / client / full，收到：" + kind)
    kinds = {"tool"} if kind == "tool" else ({"tool", "panel"} if kind == "panel" else
        ({"tool", "hook"} if kind == "hook" else
         ({"tool", "client"} if kind == "client" else {"tool", "panel", "hook", "client"})))

    root = argv[2].strip() if len(argv) > 2 and argv[2].strip() else DEFAULT_ROOT
    plugin_dir = os.path.join(root, plugin_id)
    if os.path.exists(plugin_dir):
        fail("目录已存在，不覆盖：" + plugin_dir)

    scripts_dir = os.path.join(plugin_dir, "scripts")
    plugins_dir = os.path.join(plugin_dir, "plugins")
    os.makedirs(scripts_dir)
    os.makedirs(plugins_dir)

    written = []

    def write(path: str, content: str, executable: bool = False) -> None:
        with open(path, "w", encoding="utf-8") as f:
            f.write(content)
        if executable:
            os.chmod(path, 0o755)
        written.append(path)

    write(os.path.join(plugin_dir, "package.json"), package_json(plugin_id, set(kinds)))
    write(os.path.join(plugin_dir, "cordis.patch.yml"), patch_yml())
    write(os.path.join(plugins_dir, plugin_id + ".json"), capability(plugin_id, kinds))
    write(os.path.join(scripts_dir, "tool.py"), tool_script(plugin_id), executable=True)
    if "panel" in kinds:
        write(os.path.join(scripts_dir, "panel.py"), panel_script(), executable=True)
    if "hook" in kinds:
        write(os.path.join(scripts_dir, "hook.py"), hook_script(), executable=True)
    if "client" in kinds:
        write(os.path.join(plugin_dir, "client.js"), client_bundle(plugin_id))

    print(json.dumps({
        "ok": True,
        "pluginId": plugin_id,
        "kind": kind,
        "dir": plugin_dir,
        "files": written,
        "next": "调用 reload_plugins，然后让用户在插件页启用（模型不能自己启用）",
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
