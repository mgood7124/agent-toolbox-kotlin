#!/usr/bin/env python3
# # skill:browser-use / script:page_info
# 一帧返回页面信息 + 标签列表（page_info/current_tab/list_tabs）
# 参数顺序: (无)

import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT


CODE = chr(10).join([
    'import json',
    "print(json.dumps({'info': page_info(), 'tabs': list_tabs(), 'current': current_tab()}, ensure_ascii=False, default=str))",
])

def main():
    ok, out, err = run_cli(CODE, timeout=90)
    if not ok:
        emit({'error': err.strip()[-2000:] or '读取页面信息失败'})
        return
    try:
        emit({'ok': True, 'chrome': str(CHROME), 'cdp': 'http://127.0.0.1:%d' % PORT,
              'data': json.loads(out)})
    except Exception:
        emit({'ok': True, 'raw': out.strip()[-4000:]})

if __name__ == "__main__":
    main()
