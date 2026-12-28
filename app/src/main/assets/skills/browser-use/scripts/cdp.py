#!/usr/bin/env python3
# skill:browser-use / script:cdp
# 原生 CDP 调用（对齐 cdp("Domain.method", ...)）
# 参数顺序: method params_json timeout
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

def main():
    method = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] != '' else ''
    if not method:
        emit({'error': '缺少必填参数 method，例如 DOM.getDocument'})
        return
    raw = sys.argv[2] if len(sys.argv) > 2 else ''
    timeout = int(sys.argv[3]) if len(sys.argv) > 3 and sys.argv[3] != '' else 120
    try:
        params = json.loads(raw) if raw.strip() else {}
    except Exception as e:
        emit({'error': 'params_json 不是合法 JSON: %r' % (e,)})
        return
    if not isinstance(params, dict):
        emit({'error': 'params_json 必须是 JSON 对象'})
        return
    call = 'r = cdp(%s' % json.dumps(method)
    for k, v in params.items():
        call += ', %s=%s' % (k, json.dumps(v, ensure_ascii=False))
    call += ')'
    run = call + chr(10) + 'print(json.dumps(r, ensure_ascii=False, default=str))'
    ok, out, err = run_cli(run, timeout=timeout)
    if not ok:
        emit({'error': err.strip()[-2000:] or 'CDP 调用失败'})
        return
    emit({'ok': True, 'method': method, 'result': out.strip()[-12000:]})

if __name__ == "__main__":
    main()
