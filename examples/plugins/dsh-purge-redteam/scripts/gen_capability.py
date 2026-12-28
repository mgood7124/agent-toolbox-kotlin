# -*- coding: utf-8 -*-
"""生成能力声明与工具薄壳入口。

为什么用生成而不是手写：工具的「名字 / 参数 / 顺序 / 说明」是唯一事实源（rt_main.TOOLS），
能力声明 JSON 与每个工具的入口薄壳都必须与它逐字一致。手写 26 份必然漂移 ——
而漂移的后果是「模型传了参数、脚本按错位顺序读」，静默出错。

用法（改完 rt_main.py 后跑一次）：
    python3 scripts/gen_capability.py
"""

import io
import json
import os
import sys

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(BASE, "scripts"))

import rt_main as M


TYPE_MAP = {
    "s": {"type": "string"},
    "i": {"type": "integer"},
    "n": {"type": "number"},
    "b": {"type": "boolean"},
    "a": {"type": "array", "items": {"type": "string"}},
    "o": {"type": "object"},
}

ENTRY_TEMPLATE = """# -*- coding: utf-8 -*-
# 自动生成，勿手改（改 rt_main.py 后跑 python3 scripts/gen_capability.py）。
# 本文件即工具「{tool}」的入口：宿主把正文交给 python3 -c，参数按声明顺序作为位置参数。
import glob
import os
import sys

base = os.environ.get("REDTEAM_PLUGIN_ROOT") or ""
if not base or not os.path.isdir(base):
    base = "/data/user/0/com.mcp/files/plugins/dsh-purge-redteam"
if not os.path.isdir(base):
    hits = glob.glob("/data/user/0/*/files/plugins/dsh-purge-redteam")
    base = hits[0] if hits else base
sys.path.insert(0, os.path.join(base, "scripts"))

import rt_boot

rt_boot.main("{tool}", sys.argv[1:])
"""


def param_obj(spec):
    out = {}
    for name, typ, req, desc in spec["params"]:
        item = dict(TYPE_MAP.get(typ, {"type": "string"}))
        if desc:
            item["description"] = desc
        if req:
            item["required"] = True
        out[name] = item
    return out


def main():
    scripts = os.path.join(BASE, "scripts")
    tools = []
    for name, spec in M.TOOLS.items():
        entry = "scripts/rt_t_" + name.replace("redteam_", "") + ".py"
        path = os.path.join(BASE, entry)
        with io.open(path, "w", encoding="utf-8") as f:
            f.write(ENTRY_TEMPLATE.format(tool=name))
        tools.append({
            "name": name,
            "description": spec["desc"],
            "parameters": param_obj(spec),
            "impl": {"kind": "script", "interpreter": "python3",
                     "entry": entry, "timeout": 180},
        })
    cap = {
        "target": {"id": "dsh-purge-redteam", "name": "@toolbox/dsh-purge-redteam"},
        "tools": tools,
        "ui": [{
            "id": "redteam-board",
            "title": "红队资产库",
            "slot": "composer_dock",
            "refreshMs": 0,
            "impl": {"kind": "script", "interpreter": "python3",
                     "entry": "scripts/panel.py", "timeout": 60},
        }],
    }
    out_dir = os.path.join(BASE, "plugins")
    os.makedirs(out_dir, exist_ok=True)
    out = os.path.join(out_dir, "dsh-purge-redteam.json")
    with io.open(out, "w", encoding="utf-8") as f:
        json.dump(cap, f, ensure_ascii=False, indent=2)
    print("tools:", len(tools), "->", out)


if __name__ == "__main__":
    main()
