#!/usr/bin/env python3
# skill:browser-use / script:upload
# 文件上传：用 CDP DOM.setFileInputFiles（对齐 uploads）
# 参数顺序: selector path
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

CODE = """import json
SEL = __SEL__
PATH = __PATH__
doc = cdp('DOM.getDocument')
node = cdp('DOM.querySelector', nodeId=doc['root']['nodeId'], selector=SEL)
if not node.get('nodeId'):
    print(json.dumps({'error': '找不到文件输入控件: ' + SEL}, ensure_ascii=False)); raise SystemExit(0)
cdp('DOM.setFileInputFiles', files=[PATH], nodeId=node['nodeId'])
r = js("(function(){try{const el=document.querySelector(" + json.dumps(SEL) + ");return el && el.files ? el.files.length : -1}catch(e){return -1}})()")
print(json.dumps({'selector': SEL, 'path': PATH, 'files_now': r}, ensure_ascii=False))
"""

def main():
    sel = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] else ''
    path = sys.argv[2] if len(sys.argv) > 2 and sys.argv[2] else ''
    if not sel or not path:
        emit({'error': '缺少必填参数 selector / path'})
        return
    if not os.path.exists(path):
        emit({'error': '本地文件不存在: ' + path})
        return
    code = (CODE.replace('__SEL__', json.dumps(sel))
                .replace('__PATH__', json.dumps(path)))
    data = run_json(code, timeout=120)
    if data is not None:
        emit({'ok': True, 'data': data})

if __name__ == "__main__":
    main()
