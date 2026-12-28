#!/usr/bin/env python3
# # skill:browser-use / script:click
# 点击：CSS 选择器 → 无障碍树按文本/角色 → 坐标点击
# 参数顺序: target exact role timeout_seconds

import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT


CODE = """import json
TARGET = __TARGET__
EXACT = __EXACT__
ROLE = __ROLE__
SKIP = {'RootWebArea', 'WebArea', 'Document', 'generic', 'StaticText'}
hit = None
try:
    found = js("(function(){try{return document.querySelector(" + json.dumps(TARGET) + ")?1:0}catch(e){return 0}})()")
    if str(found).strip() in ('1', 'True', 'true'):
        s = json.dumps(TARGET)
        js("(function(){try{const el=document.querySelector(" + s + ");if(el){el.scrollIntoView({block:'center'});return 1}return 0}catch(e){return 0}})()")
        js("(function(){try{const el=document.querySelector(" + s + ");if(el)el.click();return 1}catch(e){return 0}})()")
        hit = {'by': 'css', 'target': TARGET}
except Exception:
    pass
if hit is None:
    nodes = cdp('Accessibility.getFullAXTree').get('nodes', [])
    cand = []
    for n in nodes:
        role = ((n.get('role') or {}).get('value') or '')
        if role in SKIP:
            continue
        if ROLE and role != ROLE:
            continue
        name = ((n.get('name') or {}).get('value') or '').strip()
        if not name:
            continue
        if (name == TARGET) if EXACT else (TARGET in name):
            cand.append(n)
    if not cand:
        print(json.dumps({'error': '没找到元素: ' + TARGET, 'strategy': 'css+ax'}, ensure_ascii=False))
        raise SystemExit(0)
    n = cand[0]
    bid = n.get('backendDOMNodeId')
    q = cdp('DOM.getBoxModel', backendNodeId=bid)['model']['content']
    x, y = sum(q[0::2]) / 4, sum(q[1::2]) / 4
    if x < 0 or y < 0:
        js('window.scrollBy(0, ' + str(int(y)) + ')')
        q = cdp('DOM.getBoxModel', backendNodeId=bid)['model']['content']
        x, y = sum(q[0::2]) / 4, sum(q[1::2]) / 4
    click_at_xy(x, y)
    hit = {'by': 'ax', 'role': ((n.get('role') or {}).get('value')),
           'name': ((n.get('name') or {}).get('value')), 'x': x, 'y': y}
print(json.dumps({'clicked': hit, 'page': page_info()}, ensure_ascii=False))
"""

def main():
    target = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] != '' else ''
    if not target:
        emit({'error': '缺少必填参数 target'})
        return
    exact = str(sys.argv[2] if len(sys.argv) > 2 else '').strip().lower() in ('1', 'true', 'yes', 'y', 'on')
    role = sys.argv[3] if len(sys.argv) > 3 else ''
    timeout = int(sys.argv[4]) if len(sys.argv) > 4 and sys.argv[4] != '' else 120
    code = (CODE.replace('__TARGET__', json.dumps(target, ensure_ascii=False))
                .replace('__EXACT__', 'True' if exact else 'False')
                .replace('__ROLE__', json.dumps(role)))
    data = run_json(code, timeout=timeout)
    if data is not None:
        emit({'ok': True, 'result': data})

if __name__ == "__main__":
    main()
