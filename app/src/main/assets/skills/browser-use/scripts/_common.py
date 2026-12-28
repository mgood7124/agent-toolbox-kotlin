#!/usr/bin/env python3
# skill:browser-use / shared bootstrap
# 统一启动逻辑：确保 Chromium(--no-sandbox) + CDP 可用，再把一段 Python 交给 browser-use CLI 执行。
import json, os, subprocess, sys, time, urllib.request
from pathlib import Path

VENV = Path('/data/user/0/com.mcp/files/browser-use-venv')
VENV_PY = VENV / 'bin' / 'python'
CLI = VENV / 'bin' / 'browser-use'
CHROME = Path('/root/.cache/ms-playwright/chromium-1255/chrome-linux-arm64/chrome')
PROFILE = Path('/root/.config/bu-cdp')
PORT = int(os.environ.get('BU_PORT', '9333'))

def emit(obj):
    print(json.dumps(obj, ensure_ascii=False))

def env():
    e = dict(os.environ)
    e['ANONYMIZED_TELEMETRY'] = '0'
    e['BROWSER_USE_NO_UPDATE_CHECK'] = '1'
    e['BU_CDP_URL'] = 'http://127.0.0.1:%d' % PORT
    return e

def cdp_ready():
    try:
        urllib.request.urlopen('http://127.0.0.1:%d/json/version' % PORT, timeout=2).read()
        return True
    except Exception:
        return False

def ensure_chromium(wait_s=25):
    """PRoot 里 Chromium 自带 sandbox 会崩（sandbox_linux.cc:617 Permission denied），
    必须 --no-sandbox 手动起；harness 自启 Chromium 那条路在这台机器上连不上 CDP。"""
    if cdp_ready():
        return None
    if not CHROME.exists():
        return '找不到 Chromium: ' + str(CHROME) + '（先跑 browser-use install）'
    PROFILE.mkdir(parents=True, exist_ok=True)
    args = [str(CHROME), '--headless=new', '--no-sandbox', '--disable-dev-shm-usage',
            '--disable-gpu', '--remote-debugging-port=%d' % PORT, '--remote-allow-origins=*',
            '--user-data-dir=%s' % PROFILE, 'about:blank']
    out = open('/tmp/bu-cdp.log', 'ab')
    subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=out, stderr=out,
                     start_new_session=True)
    deadline = time.time() + wait_s
    while time.time() < deadline:
        if cdp_ready():
            return None
        time.sleep(0.3)
    return 'Chromium 启动后 CDP 端口仍不可用（详见 /tmp/bu-cdp.log）'

def note_action(text):
    try:
        open('/tmp/bu-last-action', 'w', encoding='utf-8').write(str(text)[:200])
    except Exception:
        pass

def run_cli(code, timeout=180):
    """把一段 Python 交给 browser-use CLI（helpers 已预导入），返回 (ok, stdout, stderr)。"""
    if 'captureScreenshot' not in code and 'page_info()' not in code and 'current_tab()' not in code:
        note_action(code.strip().splitlines()[0] if code.strip() else '')
    err = ensure_chromium()
    if err:
        return False, '', err
    try:
        p = subprocess.run([str(CLI)], input=code, text=True, capture_output=True,
                           timeout=timeout, env=env())
        return p.returncode == 0, p.stdout, p.stderr
    except subprocess.TimeoutExpired:
        return False, '', 'browser-use 执行超时（%ss）' % timeout
    except Exception as e:
        return False, '', repr(e)

def run_json(code, timeout=180):
    """跑 CLI 代码并把最后一行 stdout 当 JSON 解析；失败直接 emit 错误并返回 None。"""
    ok, out, err = run_cli(code, timeout=timeout)
    if not ok:
        emit({'error': (err.strip() or 'browser-use 执行失败')[-2000:]})
        return None
    tail = (out or '').strip().splitlines()
    if not tail:
        emit({'ok': True, 'raw': ''})
        return None
    try:
        return json.loads(tail[-1])
    except Exception:
        emit({'ok': True, 'raw': (out or '').strip()[-4000:]})
        return None
