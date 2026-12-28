#!/usr/bin/env python3
# # skill:browser-use / script:exec
# 逃生门：执行任意 browser-use CLI Python（helpers 已预导入）
# 参数顺序: code timeout

import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

def get(i, d=None):
    return sys.argv[i] if len(sys.argv) > i and sys.argv[i] != '' else d

def to_bool(v, default=False):
    if v is None:
        return default
    return str(v).strip().lower() in ('1', 'true', 'yes', 'y', 'on')

def main():
    code = get(1)
    if not code:
        emit({'error': '缺少必填参数 code'})
        return
    ok, out, err = run_cli(code, timeout=int(get(2, '180')))
    res = {'ok': ok, 'stdout': out.strip()}
    if not ok:
        res['error'] = err.strip()[-2000:] or 'browser-use 执行失败'
    emit(res)

if __name__ == "__main__":
    main()
