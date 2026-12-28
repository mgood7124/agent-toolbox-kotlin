#!/usr/bin/env python3
# skill:browser-use / script:text
# 提取正文纯文本（selector 限定区域可选）
# 参数顺序: selector max_chars
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

def main():
    sel = sys.argv[1] if len(sys.argv) > 1 else ''
    max_chars = int(sys.argv[2]) if len(sys.argv) > 2 and sys.argv[2] != '' else 8000
    if sel:
        expr = ("(function(){try{const el=document.querySelector(%s);return el?(el.innerText||el.textContent||''):''}catch(e){return ''}})()" % json.dumps(sel))
    else:
        expr = "(function(){return document.body?(document.body.innerText||''):''})()"
    code = 'print(json.dumps(js(%s), ensure_ascii=False))' % json.dumps(expr)
    ok, out, err = run_cli(code, timeout=120)
    if not ok:
        emit({'error': err.strip()[-2000:] or '提取失败'})
        return
    try:
        txt = json.loads(out.strip().splitlines()[-1])
    except Exception:
        txt = out.strip()
    if not isinstance(txt, str):
        txt = str(txt)
    emit({'ok': True, 'chars': len(txt), 'truncated': len(txt) > max_chars, 'text': txt[:max_chars]})

if __name__ == "__main__":
    main()
