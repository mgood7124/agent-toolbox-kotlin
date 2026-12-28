#!/bin/bash
# 输出 pwsh-web-bridge 的 PowerShell 模板源码（供 agent 用 web_write_file 写到用户 Windows 目录）
# $1 = which: https | http | ws | start | serve（默认 https）
WHICH="${1:-https}"
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
case "$WHICH" in
  https) cat "$DIR/pwsh-https-proxy.ps1" ;;
  http)  cat "$DIR/pwsh-http-proxy.ps1" ;;
  ws)    cat "$DIR/pwsh-ws-terminal.ps1" ;;
  start) cat "$DIR/pwsh-web-bridge-start.ps1" ;;
  serve) cat "$DIR/pwsh-web-bridge-serve.ps1" ;;
  cert)  base64 "$DIR/pwsh-web-bridge.p12" ;;
  *) echo "未知模板: $WHICH（可选 https / http / ws / start / serve / cert）" >&2; exit 1 ;;
esac
