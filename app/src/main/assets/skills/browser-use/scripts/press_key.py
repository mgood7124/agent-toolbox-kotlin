#!/usr/bin/env python3
# skill:browser-use / script:press_key
# 按键（对齐 press_key/dispatch_key）
# 参数顺序: key times
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

CODE = """import json
KEY = __KEY__
N = __N__
for i in range(N):
    press_key(KEY)
print(json.dumps({'pressed': KEY, 'times': N, 'page': page_info()}, ensure_ascii=False))
"""

def main():
    key = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] != '' else ''
    if not key:
        emit({'error': '缺少必填参数 key，例如 Enter / Escape / ArrowDown'})
        return
    n = int(sys.argv[2]) if len(sys.argv) > 2 and sys.argv[2] != '' else 1
    code = CODE.replace('__KEY__', json.dumps(key)).replace('__N__', str(max(1, min(n, 200))))
    data = run_json(code, timeout=120)
    if data is not None:
        emit({'ok': True, 'result': data})

if __name__ == "__main__":
    main()
