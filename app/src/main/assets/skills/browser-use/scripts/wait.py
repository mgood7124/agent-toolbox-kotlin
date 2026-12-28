#!/usr/bin/env python3
# skill:browser-use / script:wait
# 等待：load / selector / gone / text / network_idle / timeout
# 参数顺序: mode arg timeout_seconds
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

CODE = """import json, time
MODE = __MODE__
ARG = __ARG__
LIMIT = __LIMIT__
out = {'mode': MODE}
if MODE == 'load':
    wait_for_load()
    out['ok'] = True
elif MODE == 'selector':
    if not ARG:
        print(json.dumps({'error': 'mode=selector 需要 arg'}, ensure_ascii=False)); raise SystemExit(0)
    wait_for_element(ARG)
    out['ok'] = True
elif MODE == 'gone':
    if not ARG:
        print(json.dumps({'error': 'mode=gone 需要 arg'}, ensure_ascii=False)); raise SystemExit(0)
    deadline = time.time() + LIMIT
    seen = True
    while time.time() < deadline:
        n = js("(function(){try{return document.querySelector(" + json.dumps(ARG) + ")?1:0}catch(e){return 0}})()")
        if str(n).strip() in ('0', 'False', 'false', 'None', ''):
            seen = False
            break
        time.sleep(0.25)
    out['ok'] = not seen
elif MODE == 'text':
    if not ARG:
        print(json.dumps({'error': 'mode=text 需要 arg'}, ensure_ascii=False)); raise SystemExit(0)
    deadline = time.time() + LIMIT
    found = False
    while time.time() < deadline:
        n = js("(function(){try{return document.body && document.body.innerText.indexOf(" + json.dumps(ARG) + ") >= 0 ? 1 : 0}catch(e){return 0}})()")
        if str(n).strip() in ('1', 'True', 'true'):
            found = True
            break
        time.sleep(0.25)
    out['ok'] = found
elif MODE == 'network_idle':
    # 用 Performance/Resource Timing 近似：最近 500ms 没有新资源完成即视为静默
    deadline = time.time() + LIMIT
    last = None
    stable = 0
    while time.time() < deadline:
        n = js("(function(){try{return performance.getEntriesByType('resource').length}catch(e){return -1}})()")
        if str(n) == str(last):
            stable += 1
            if stable >= 2:
                break
        else:
            stable = 0
            last = n
        time.sleep(0.25)
    out['ok'] = True
    out['resources'] = last
elif MODE == 'timeout':
    time.sleep(LIMIT)
    out['ok'] = True
else:
    print(json.dumps({'error': '不支持的 mode: ' + str(MODE)}, ensure_ascii=False)); raise SystemExit(0)
out['page'] = page_info()
print(json.dumps(out, ensure_ascii=False))
"""

def main():
    mode = (sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] else 'load').lower()
    arg = sys.argv[2] if len(sys.argv) > 2 else ''
    limit = float(sys.argv[3]) if len(sys.argv) > 3 and sys.argv[3] != '' else 15.0
    code = (CODE.replace('__MODE__', json.dumps(mode))
                .replace('__ARG__', json.dumps(arg, ensure_ascii=False))
                .replace('__LIMIT__', str(limit)))
    data = run_json(code, timeout=int(limit) + 90)
    if data is not None:
        emit({'ok': True, 'result': data})

if __name__ == "__main__":
    main()
