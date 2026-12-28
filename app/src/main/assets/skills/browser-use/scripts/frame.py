#!/usr/bin/env python3
# skill:browser-use / script:frame
# iframe 列表与切换（对齐 iframe_target；跨源需要 CDP 会话，受限时会明确报错）
# 参数顺序: action target
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

CODE = """import json
ACTION = __ACTION__
TARGET = __TARGET__
if ACTION == 'list':
    r = js("(function(){try{return JSON.stringify([...document.querySelectorAll('iframe')].map((f,i)=>({i:i,src:f.src,id:f.id,name:f.name,w:f.clientWidth,h:f.clientHeight}))) }catch(e){return '[]'}})()")
    print(json.dumps({'frames': json.loads(r) if isinstance(r, str) else r}, ensure_ascii=False))
elif ACTION == 'target':
    r = iframe_target(TARGET)
    print(json.dumps({'target': r}, ensure_ascii=False, default=str))
else:
    print(json.dumps({'error': '不支持的 action: ' + str(ACTION)}, ensure_ascii=False))
"""

def main():
    a = (sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] else 'list').lower()
    t = sys.argv[2] if len(sys.argv) > 2 else ''
    code = CODE.replace('__ACTION__', json.dumps(a)).replace('__TARGET__', json.dumps(t) if t else 'None')
    data = run_json(code, timeout=120)
    if data is not None:
        emit({'ok': True, 'data': data})

if __name__ == "__main__":
    main()
