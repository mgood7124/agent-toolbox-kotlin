#!/usr/bin/env python3
# skill:browser-use / script:download
# 下载：list 已下载文件 / url 直接下载 / click 触发点击下载
# 参数顺序: action arg
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

DOWNLOAD_DIR = '/root/Downloads'

CODE = """import json
ACTION = __ACTION__
ARG = __ARG__
out = {}
if ACTION == 'url':
    import urllib.request
    data = http_get(ARG)
    p = __DIR__ + '/' + ARG.split('/')[-1].split('?')[0][:80]
    open(p, 'wb').write(data)
    out = {'saved': p, 'size': len(data)}
elif ACTION == 'click':
    js("(function(){try{const el=document.querySelector(" + json.dumps(ARG) + ");if(el){el.click();return 1}return 0}catch(e){return 0}})()")
    out = {'clicked': ARG, 'note': '浏览器可能触发下载；稍后用 action=list 查看落盘文件'}
else:
    out = {'error': '不支持的 action: ' + str(ACTION)}
print(json.dumps(out, ensure_ascii=False, default=str))
"""

def main():
    a = (sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] else 'list').lower()
    arg = sys.argv[2] if len(sys.argv) > 2 else ''
    if a == 'list':
        files = []
        if os.path.isdir(DOWNLOAD_DIR):
            for n in sorted(os.listdir(DOWNLOAD_DIR))[:200]:
                p = os.path.join(DOWNLOAD_DIR, n)
                if os.path.isfile(p):
                    files.append({'name': n, 'size': os.path.getsize(p)})
        emit({'ok': True, 'dir': DOWNLOAD_DIR, 'files': files})
        return
    code = (CODE.replace('__ACTION__', json.dumps(a))
                .replace('__ARG__', json.dumps(arg, ensure_ascii=False))
                .replace('__DIR__', json.dumps(DOWNLOAD_DIR)))
    data = run_json(code, timeout=180)
    if data is not None:
        emit({'ok': True, 'data': data})

if __name__ == "__main__":
    main()
