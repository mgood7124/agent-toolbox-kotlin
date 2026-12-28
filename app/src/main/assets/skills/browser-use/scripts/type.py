#!/usr/bin/env python3
# # skill:browser-use / script:type
# 输入文本（fill_input，失败回退 type_text），可选回车，回读 value 验证
# 参数顺序: selector text submit timeout_seconds

import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT


CODE = """import json
SEL = __SEL__
TEXT = __TEXT__
SUBMIT = __SUBMIT__
JS_SEL = json.dumps(SEL)
out = None
try:
    js("(function(){try{const el=document.querySelector(" + JS_SEL + ");if(el){el.focus();el.scrollIntoView({block:'center'});return 1}return 0}catch(e){return 0}})()")
    fill_input(SEL, TEXT)
    out = {'by': 'fill_input'}
except Exception as e:
    out = {'by': 'type_text', 'fallback_reason': repr(e)[:200]}
    js("(function(){try{const el=document.querySelector(" + JS_SEL + ");if(el)el.focus();return 1}catch(e){return 0}})()")
    type_text(TEXT)
if SUBMIT:
    press_key('Enter')
out['value'] = js("(function(){try{const el=document.querySelector(" + JS_SEL + ");return el?String(el.value||el.textContent||''):''}catch(e){return ''}})()")
print(json.dumps(out, ensure_ascii=False))
"""

def main():
    sel = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] != '' else ''
    text = sys.argv[2] if len(sys.argv) > 2 else None
    if not sel:
        emit({'error': '缺少必填参数 selector'})
        return
    if text is None:
        emit({'error': '缺少必填参数 text'})
        return
    submit = str(sys.argv[3] if len(sys.argv) > 3 else '').strip().lower() in ('1', 'true', 'yes', 'y', 'on')
    timeout = int(sys.argv[4]) if len(sys.argv) > 4 and sys.argv[4] != '' else 120
    code = (CODE.replace('__SEL__', json.dumps(sel, ensure_ascii=False))
                .replace('__TEXT__', json.dumps(text, ensure_ascii=False))
                .replace('__SUBMIT__', 'True' if submit else 'False'))
    data = run_json(code, timeout=timeout)
    if data is not None:
        emit({'ok': True, 'result': data})

if __name__ == "__main__":
    main()
