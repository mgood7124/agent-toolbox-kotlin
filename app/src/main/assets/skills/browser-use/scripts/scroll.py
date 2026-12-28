#!/usr/bin/env python3
# skill:browser-use / script:scroll
# 滚动（对齐 scroll(x, y)）
# 参数顺序: dx dy
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

CODE = """import json
DX = __DX__
DY = __DY__
scroll(DX, DY)
print(json.dumps({'scrolled': [DX, DY], 'page': page_info()}, ensure_ascii=False))
"""

def main():
    dx = int(sys.argv[1]) if len(sys.argv) > 1 and sys.argv[1] != '' else 0
    dy = int(sys.argv[2]) if len(sys.argv) > 2 and sys.argv[2] != '' else 600
    data = run_json(CODE.replace('__DX__', str(dx)).replace('__DY__', str(dy)), timeout=120)
    if data is not None:
        emit({'ok': True, 'result': data})

if __name__ == "__main__":
    main()
