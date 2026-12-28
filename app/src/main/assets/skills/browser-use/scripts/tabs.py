#!/usr/bin/env python3
# skill:browser-use / script:tabs
# 标签页：list / new / switch / close（对齐 list_tabs/switch_tab/close_tab/current_tab）
# 参数顺序: action target url
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

CODE = """import json
ACTION = __ACTION__
TARGET = __TARGET__
URL = __URL__
if ACTION == 'new':
    new_tab(URL) if URL else new_tab()
elif ACTION == 'switch':
    switch_tab(TARGET)
elif ACTION == 'close':
    close_tab(TARGET)
elif ACTION == 'activate':
    activate_tab(TARGET)
elif ACTION == 'ensure':
    ensure_real_tab()
elif ACTION != 'list':
    print(json.dumps({'error': '不支持的 action: ' + str(ACTION)}, ensure_ascii=False))
    raise SystemExit(0)
print(json.dumps({'tabs': list_tabs(), 'current': current_tab()}, ensure_ascii=False, default=str))
"""

def main():
    a = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] else 'list'
    t = sys.argv[2] if len(sys.argv) > 2 else ''
    u = sys.argv[3] if len(sys.argv) > 3 else ''
    code = (CODE.replace('__ACTION__', json.dumps(a.lower()))
                .replace('__TARGET__', json.dumps(t) if t else 'None')
                .replace('__URL__', json.dumps(u) if u else 'None'))
    data = run_json(code, timeout=120)
    if data is not None:
        emit({'ok': True, 'data': data})

if __name__ == "__main__":
    main()
