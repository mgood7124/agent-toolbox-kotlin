#!/usr/bin/env python3
# skill:browser-use / script:mouse
# 坐标点击（对齐 click_at_xy，穿透 iframe/shadow）
# 参数顺序: x y verify
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

CODE = """import json
X = __X__
Y = __Y__
click_at_xy(X, Y)
out = {'clicked_at': [X, Y]}
if __VERIFY__:
    out['page'] = page_info()
print(json.dumps(out, ensure_ascii=False))
"""

def main():
    try:
        x = float(sys.argv[1]); y = float(sys.argv[2])
    except Exception:
        emit({'error': '缺少必填参数 x / y'})
        return
    verify = str(sys.argv[3] if len(sys.argv) > 3 else '').strip().lower() in ('1', 'true', 'yes', 'y', 'on')
    code = (CODE.replace('__X__', str(x)).replace('__Y__', str(y))
                .replace('__VERIFY__', 'True' if verify else 'False'))
    data = run_json(code, timeout=120)
    if data is not None:
        emit({'ok': True, 'result': data})

if __name__ == "__main__":
    main()
