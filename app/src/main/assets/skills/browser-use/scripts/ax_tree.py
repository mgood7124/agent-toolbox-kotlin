#!/usr/bin/env python3
# # skill:browser-use / script:ax_tree
# 无障碍树：上游首选的元素定位方式（role/name/坐标）
# 参数顺序: role max

import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT


CODE = """import json
ROLE = %s
LIMIT = %d
nodes = cdp('Accessibility.getFullAXTree').get('nodes', [])
out = []
for n in nodes:
    role = ((n.get('role') or {}).get('value') or '')
    if ROLE and role != ROLE:
        continue
    name = ((n.get('name') or {}).get('value') or '').strip()
    if not name:
        continue
    bid = n.get('backendDOMNodeId')
    box = None
    if bid:
        try:
            q = cdp('DOM.getBoxModel', backendNodeId=bid)['model']['content']
            box = {'x': round(sum(q[0::2]) / 4, 1), 'y': round(sum(q[1::2]) / 4, 1),
                   'w': round(q[2] - q[0], 1), 'h': round(q[5] - q[1], 1)}
        except Exception:
            box = None
    out.append({'role': role, 'name': name[:120], 'backendDOMNodeId': bid, 'box': box})
    if len(out) >= LIMIT:
        break
print(json.dumps({'total_ax_nodes': len(nodes), 'items': out}, ensure_ascii=False))
"""

def main():
    role = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] != '' else ''
    limit = int(sys.argv[2]) if len(sys.argv) > 2 and sys.argv[2] != '' else 60
    data = run_json(CODE % (json.dumps(role), limit), timeout=150)
    if data is not None:
        emit({'ok': True, 'data': data})

if __name__ == "__main__":
    main()
