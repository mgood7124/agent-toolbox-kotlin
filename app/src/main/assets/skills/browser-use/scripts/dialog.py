#!/usr/bin/env python3
# skill:browser-use / script:dialog
# JS 弹窗：list 事件 / accept / dismiss（对齐 Page.javascriptDialogOpening + handleJavaScriptDialog）
# 参数顺序: action prompt_text
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

def main():
    a = (sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] else 'list').lower()
    txt = sys.argv[2] if len(sys.argv) > 2 else ''
    if a == 'list':
        code = chr(10).join([
            'import json',
            'try:',
            '    ev = drain_events()',
            'except Exception as e:',
            '    ev = []',
            'print(json.dumps({"events": ev if isinstance(ev, (list, dict)) else str(ev)}, ensure_ascii=False, default=str))',
        ])
    elif a == 'accept':
        code = ('try:' + chr(10) +
                '    r = cdp("Page.handleJavaScriptDialog", accept=True, promptText=%s)' % json.dumps(txt) + chr(10) +
                'except Exception as e:' + chr(10) +
                '    print(json.dumps({"error": repr(e)[:300], "hint": "没有待处理弹窗时 CDP 会报 no dialog is showing"}, ensure_ascii=False))' + chr(10) +
                '    raise SystemExit(0)' + chr(10) +
                'print(json.dumps({"result": r}, ensure_ascii=False, default=str))')
    elif a == 'dismiss':
        code = ('try:' + chr(10) +
                '    r = cdp("Page.handleJavaScriptDialog", accept=False)' + chr(10) +
                'except Exception as e:' + chr(10) +
                '    print(json.dumps({"error": repr(e)[:300], "hint": "没有待处理弹窗时 CDP 会报 no dialog is showing"}, ensure_ascii=False))' + chr(10) +
                '    raise SystemExit(0)' + chr(10) +
                'print(json.dumps({"result": r}, ensure_ascii=False, default=str))')
    else:
        emit({'error': '不支持的 action: ' + str(a)})
        return
    data = run_json(code, timeout=120)
    if data is not None:
        emit({'ok': True, 'data': data})

if __name__ == "__main__":
    main()
