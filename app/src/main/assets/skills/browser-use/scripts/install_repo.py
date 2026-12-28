#!/usr/bin/env python3
# skill:browser-use / script:install_repo
# 拉取 browser-use 源码（环境安装的前置：依赖要从源码目录 -e 安装）。
# 参数顺序: dest ref
import sys, os, json, subprocess
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')

REPO = 'https://github.com/browser-use/browser-use.git'
DEFAULT_DEST = '/storage/emulated/0/Work/browser-use'


def emit(o):
    print(json.dumps(o, ensure_ascii=False))


def main():
    dest = (sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] else DEFAULT_DEST)
    ref = (sys.argv[2] if len(sys.argv) > 2 and sys.argv[2] else '')
    if os.path.isdir(os.path.join(dest, 'browser_use')):
        emit({'ok': True, 'dest': dest, 'already': True}); return
    parent = os.path.dirname(dest)
    try:
        os.makedirs(parent, exist_ok=True)
    except Exception as e:
        emit({'ok': False, 'error': '无法创建目录 %s: %r' % (parent, e)}); return
    cmd = ['git', 'clone', '--depth', '1']
    if ref:
        cmd += ['--branch', ref]
    cmd += [REPO, dest]
    try:
        p = subprocess.run(cmd, capture_output=True, text=True, timeout=900)
    except Exception as e:
        emit({'ok': False, 'error': repr(e)}); return
    ok = p.returncode == 0 and os.path.isdir(os.path.join(dest, 'browser_use'))
    emit({'ok': ok, 'dest': dest,
          'detail': ((p.stdout or '') + (p.stderr or '')).strip()[-600:] if not ok else 'cloned'})
    if not ok:
        emit({'ok': False, 'error': 'git clone 失败（检查网络/存储权限）',
              'detail': ((p.stdout or '') + (p.stderr or '')).strip()[-600:]})


if __name__ == '__main__':
    main()
