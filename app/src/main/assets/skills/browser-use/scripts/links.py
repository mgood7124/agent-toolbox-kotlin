#!/usr/bin/env python3
# skill:browser-use / script:links
# 列出页面链接（title + href），可按文本/域名过滤
# 参数顺序: filter max
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

def main():
    flt = sys.argv[1] if len(sys.argv) > 1 else ''
    n = int(sys.argv[2]) if len(sys.argv) > 2 and sys.argv[2] != '' else 60
    expr = ("(function(){try{return JSON.stringify([...document.querySelectorAll('a[href]')]"
            ".map(a=>({t:(a.innerText||a.textContent||'').trim().slice(0,120), h:a.href}))"
            ".filter(x=>x.h && (__FLT__ === '' || x.t.indexOf(__FLT__)>=0 || x.h.indexOf(__FLT__)>=0))"
            ".slice(0, __N__))}catch(e){return '[]'}})()")
    expr = expr.replace('__FLT__', json.dumps(flt, ensure_ascii=False)).replace('__N__', str(max(1, n)))
    code = 'print(json.dumps(js(%s), ensure_ascii=False))' % json.dumps(expr)
    ok, out, err = run_cli(code, timeout=120)
    if not ok:
        emit({'error': err.strip()[-2000:] or '读取链接失败'})
        return
    try:
        data = json.loads(out.strip().splitlines()[-1])
        if isinstance(data, str):
            data = json.loads(data)
        emit({'ok': True, 'count': len(data), 'links': data})
    except Exception:
        emit({'ok': True, 'raw': out.strip()[-4000:]})

if __name__ == "__main__":
    main()
