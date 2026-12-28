#!/usr/bin/env python3
# skill:browser-use / script:recording
# 录制：start / stop / status（对齐 start_recording/stop_recording/recording_dir）
# 参数顺序: action name title
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

def main():
    a = (sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] else 'status').lower()
    name = sys.argv[2] if len(sys.argv) > 2 and sys.argv[2] else 'browser-use-task'
    title = sys.argv[3] if len(sys.argv) > 3 and sys.argv[3] else name
    if a == 'start':
        code = ('r = start_recording(%s, title=%s)' % (json.dumps(name), json.dumps(title, ensure_ascii=False))
                + chr(10) + 'print(json.dumps({"dir": str(r)}, ensure_ascii=False))')
    elif a == 'stop':
        code = 'r = stop_recording()' + chr(10) + 'print(json.dumps({"result": str(r)}, ensure_ascii=False))'
    else:
        code = 'print(json.dumps({"dir": str(recording_dir())}, ensure_ascii=False))'
    data = run_json(code, timeout=120)
    if data is not None:
        emit({'ok': True, 'data': data})

if __name__ == "__main__":
    main()
