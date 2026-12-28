#!/usr/bin/env python3
# 技能自带的环境安装器：首次使用时把 browser-use 装进 venv 并拉 Chromium。
#
# 为什么需要它：venv 与 Chromium 合计约 600MB，不适合打进 APK；
# 但用户装上 App 就该能直接用，不能要求手工敲命令。
# ensure.py 检测到 venv/Chromium 缺失时会调用本脚本自动补装。
#
# 实测踩过的坑（别改回去）：
#  - uv venv 在外部存储会因不支持 symlink 失败（os error 38）→ 必须用 python3 -m venv
#  - venv 必须建在应用私有目录（filesDir），外部存储的 symlink 同样不可用
#  - uv pip install 不接受 --retries，只认 --no-cache
#  - Chromium 由 browser-use install 拉 Playwright 版，需要 rootfs 里有 python3
#
# 参数顺序: repo_path
# 输出：JSON {ok, steps[], venv, cli, chrome, errors[]}

import json, os, shutil, subprocess, sys, time
from pathlib import Path

VENV = Path('/data/user/0/com.mcp/files/browser-use-venv')
CLI = VENV / 'bin' / 'browser-use'
CHROME_GLOB = '/root/.cache/ms-playwright/chromium-*'
DEFAULT_REPO = '/storage/emulated/0/Work/browser-use'
PYPI = 'https://pypi.org/simple'


def emit(o):
    print(json.dumps(o, ensure_ascii=False))


def run(cmd, timeout=1800, cwd=None):
    """跑一条命令，返回 (ok, 输出尾部)。"""
    try:
        p = subprocess.run(cmd, shell=isinstance(cmd, str), capture_output=True,
                           text=True, timeout=timeout, cwd=cwd)
        out = (p.stdout or '') + (p.stderr or '')
        return p.returncode == 0, out.strip()[-800:]
    except subprocess.TimeoutExpired:
        return False, 'timeout after %ss' % timeout
    except Exception as e:
        return False, repr(e)


def find_chrome():
    import glob
    for p in sorted(glob.glob(CHROME_GLOB), reverse=True):
        for name in ('chrome-linux-arm64/chrome', 'chrome-linux/chrome'):
            c = Path(p) / name
            if c.exists():
                return str(c)
    return None


def main():
    repo = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] else DEFAULT_REPO
    steps = []
    errors = []

    # 1) venv
    if not CLI.exists():
        if not Path(repo).exists():
            errors.append('源码目录不存在: %s（技能需要 browser-use 源码；请先 git clone 或放到该路径）' % repo)
            emit({'ok': False, 'steps': steps, 'errors': errors}); return
        if VENV.exists():
            shutil.rmtree(VENV, ignore_errors=True)
        ok, out = run(['python3', '-m', 'venv', str(VENV)], timeout=300)
        steps.append({'step': 'venv', 'ok': ok, 'detail': out[-200:]})
        if not ok:
            errors.append('创建 venv 失败: ' + out[-400:])
            emit({'ok': False, 'steps': steps, 'errors': errors}); return

        # 2) 依赖（-e . 装本项目）
        pip_cmd = [str(VENV / 'bin' / 'python'), '-m', 'pip', 'install', '--no-cache-dir',
                   '-i', PYPI, '-e', repo]
        ok, out = run(pip_cmd, timeout=1800, cwd=repo)
        if not ok:
            # 退路：uv（如果有）
            uv = shutil.which('uv')
            if uv:
                ok, out = run([uv, 'pip', 'install', '--no-cache', '-i', PYPI, '-e', repo],
                              timeout=1800, cwd=repo)
        steps.append({'step': 'deps', 'ok': ok, 'detail': out[-300:]})
        if not ok:
            errors.append('安装依赖失败: ' + out[-500:])
            emit({'ok': False, 'steps': steps, 'errors': errors}); return

    # 3) Chromium
    chrome = find_chrome()
    if not chrome:
        ok, out = run([str(CLI), 'install'], timeout=1800)
        steps.append({'step': 'chromium', 'ok': ok, 'detail': out[-300:]})
        chrome = find_chrome()
        if not chrome:
            errors.append('Chromium 未就绪: ' + out[-500:])

    emit({'ok': not errors, 'steps': steps, 'venv': str(VENV), 'cli': str(CLI),
          'chrome': chrome, 'errors': errors})


if __name__ == '__main__':
    main()
