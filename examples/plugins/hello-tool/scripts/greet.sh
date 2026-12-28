#!/usr/bin/env bash
    # 插件脚本：参数按能力声明里的顺序作为位置参数传入（$1=name, $2=times）。
    # 约定：stdout 就是工具返回值，退出码非 0 会被宿主渲染成 {"error": ...}。
    set -euo pipefail
    
    name="${1:-world}"
    times="${2:-1}"
    
    case "$times" in
      ''|*[!0-9]*) times=1 ;;
    esac
    
    for i in $(seq 1 "$times"); do
      echo "Hello, $name! (第 $i 次)"
    done
    