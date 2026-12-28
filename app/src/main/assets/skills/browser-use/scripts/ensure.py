#!/usr/bin/env python3
# skill:browser-use / script:ensure
# 确保浏览器可用；缺环境时**自动安装**（源码 / venv / 依赖 / Chromium），再起 no-sandbox Chromium。幂等。
# 参数顺序: auto_install
import sys, os, json, subprocess
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, ensure_chromium, CHROME, CLI, VENV_PY, PORT, VENV

HERE = os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts'
INSTALLER = os.path.join(HERE, 'install_env.py')
REPO_FETCHER = os.path.join(HERE, 'install_repo.py')
DEFAULT_REPO = '/storage/emulated/0/Work/browser-use'


def auto_install(repo=''):
    """先补源码（缺失时 git clone），再跑安装器。返回 (ok, 日志)。"""
    logs = []
    target = repo or DEFAULT_REPO
    if not os.path.isdir(os.path.join(target, 'browser_use')):
        try:
            p = subprocess.run([sys.executable, REPO_FETCHER, target],
                               capture_output=True, text=True, timeout=900)
            logs.append('clone: ' + ((p.stdout or p.stderr or '').strip()[-300:]))
        except Exception as e:
            logs.append('clone err: %r' % (e,))
    try:
        p = subprocess.run([sys.executable, INSTALLER, target],
                           capture_output=True, text=True, timeout=1800)
        logs.append('install: ' + (p.stdout or p.stderr or '').strip()[-500:])
        return p.returncode == 0, chr(10).join(logs)
    except Exception as e:
        return False, chr(10).join(logs + [repr(e)])


def main():
    auto = (sys.argv[1] if len(sys.argv) > 1 else '1').lower() not in ('0', 'false', 'no', 'off')
    problems = []

    missing = []
    if not os.path.isdir(os.path.join(DEFAULT_REPO, 'browser_use')):
        missing.append('源码')
    if not VENV_PY.exists():
        missing.append('venv')
    if not CLI.exists():
        missing.append('cli')
    if not CHROME.exists():
        missing.append('chromium')

    install_log = None
    if missing and auto:
        ok, install_log = auto_install()
        if not ok:
            problems.append('自动安装失败（见 install_log）')
    elif missing:
        problems.append('缺少: ' + '、'.join(missing) + '（传 auto_install=true 可自动补装）')

    if not VENV_PY.exists():
        problems.append('venv 不存在: ' + str(VENV))
    if not CLI.exists():
        problems.append('CLI 不存在: ' + str(CLI))
    if not CHROME.exists():
        problems.append('Chromium 不存在: ' + str(CHROME))

    if problems:
        emit({'ok': False, 'problems': problems, 'auto_install_log': install_log,
              'hint': '检查网络与 rootfs 内的 python3/pip；也可手动执行 python3 scripts/install_env.py'})
        return

    err = ensure_chromium()
    if err:
        emit({'ok': False, 'problems': [err], 'log': '/tmp/bu-cdp.log'}); return
    emit({'ok': True, 'cdp': 'http://127.0.0.1:%d' % PORT, 'chrome': str(CHROME),
          'cli': str(CLI), 'auto_installed': bool(install_log),
          'install_log': install_log,
          'hint': '就绪；后续 browser_use_* 复用同一 Chromium'})


if __name__ == '__main__':
    main()
