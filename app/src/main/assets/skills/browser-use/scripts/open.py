#!/usr/bin/env python3
# # skill:browser-use / script:open
# 打开网址并等加载完成
# 参数顺序: url reuse timeout_seconds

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
    url = get(1)
    if not url:
        emit({'error': '缺少必填参数 url'})
        return
    reuse = to_bool(get(2), False)
    timeout = int(get(3, '120'))
    nav = 'goto_url(%s)' % json.dumps(url) if reuse else 'new_tab(%s)' % json.dumps(url)
    code = chr(10).join([nav, 'wait_for_load()', 'import json',
                         'print(json.dumps(page_info(), ensure_ascii=False))'])
    ok, out, err = run_cli(code, timeout=timeout)
    if not ok:
        emit({'error': err.strip()[-2000:] or '打开失败'})
        return
    try:
        emit({'ok': True, 'cdp': 'http://127.0.0.1:%d' % PORT, 'page': json.loads(out)})
    except Exception:
        emit({'ok': True, 'raw': out.strip()[-4000:]})

if __name__ == "__main__":
    main()
