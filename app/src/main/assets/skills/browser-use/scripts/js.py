#!/usr/bin/env python3
# skill:browser-use / script:js
# 在页面执行 JS 表达式并返回结果（对齐 js()/cdp Runtime.evaluate）
# 参数顺序: code timeout
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

def main():
    code = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] != '' else ''
    if not code:
        emit({'error': '缺少必填参数 code'})
        return
    timeout = int(sys.argv[2]) if len(sys.argv) > 2 and sys.argv[2] != '' else 120
    expr = json.dumps(code)
    run = ('r = js(%s)' % expr) + chr(10) + 'print(json.dumps(r, ensure_ascii=False, default=str))'
    ok, out, err = run_cli(run, timeout=timeout)
    if not ok:
        emit({'error': err.strip()[-2000:] or 'JS 执行失败'})
        return
    emit({'ok': True, 'result': out.strip()[-8000:]})

if __name__ == "__main__":
    main()
