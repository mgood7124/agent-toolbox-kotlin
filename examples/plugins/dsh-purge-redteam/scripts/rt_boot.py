# -*- coding: utf-8 -*-
"""统一工具入口：把「一次工具调用」转成 JSON 打到 stdout。"""

import json
import sys


def main(tool, argv):
    try:
        import rt_main as M
        import rt_dispatch as D
    except Exception as e:
        print(json.dumps({"ok": False, "error": "插件脚本加载失败: " + str(e)},
                         ensure_ascii=False))
        return
    spec = M.TOOLS.get(tool)
    if spec is None:
        print(json.dumps({"ok": False, "error": "未知工具 " + tool}, ensure_ascii=False))
        return
    names = [p[0] for p in spec["params"]]
    padded = list(argv) + [""] * (len(names) - len(argv))
    try:
        res = D.run_with_names(tool, names, padded)
    except Exception as e:
        print(json.dumps({"ok": False, "error": "工具执行异常: " + str(e)},
                         ensure_ascii=False))
        return
    print(json.dumps(res, ensure_ascii=False, indent=1))


def panel():
    try:
        import rt_dispatch as D
        raw = sys.stdin.read()
        res = D.render_panel(raw)
    except Exception as e:
        res = {"title": "红队资产库", "nodes": [
            {"type": "text", "text": "面板取数失败：" + str(e), "style": "hint"}]}
    print(json.dumps(res, ensure_ascii=False))
