#!/usr/bin/env python3
# skill:browser-use / script:screenshot
# 截图当前页并复制到可读路径
# 参数顺序: output
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

import shutil
DEFAULT_OUT = '/storage/emulated/0/Work/browser-use-shot.png'

def main():
    out_path = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] != '' else DEFAULT_OUT
    ok, out, err = run_cli('print(capture_screenshot())', timeout=120)
    if not ok:
        emit({'error': err.strip()[-2000:] or '截图失败'})
        return
    src = out.strip().splitlines()[-1].strip() if out.strip() else ''
    if not src or not os.path.exists(src):
        emit({'error': '截图未生成: ' + (src or '(无输出)')})
        return
    try:
        shutil.copyfile(src, out_path)
    except Exception as e:
        emit({'error': '无法复制到 %s: %r' % (out_path, e), 'source': src})
        return
    emit({'ok': True, 'path': out_path, 'source': src, 'size': os.path.getsize(out_path)})

if __name__ == "__main__":
    main()
