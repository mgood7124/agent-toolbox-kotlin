# 快速参考

## 两条路径

| 路径 | 脚本 | 端口 | 浏览器 |
|---|---|---|---|
| **HTTPS 代理（默认）** | `pwsh-https-proxy.ps1` | 18765 | `fetch('https://127.0.0.1:18765/run')` |
| HTTP 代理（明文，仅调试） | `pwsh-http-proxy.ps1` | 18765 | `fetch('http://127.0.0.1:18765/run')` |
| WS 终端（独立，明文） | `pwsh-ws-terminal.ps1` | 18766 | `http://127.0.0.1:18766/?token=xxx` |
| **Web 页面 + wss（同一端口）** | `pwsh-https-proxy.ps1` | 18765 | `https://127.0.0.1:18765/?token=xxx` |

## 启动命令

```powershell
# PS 7
pwsh -ExecutionPolicy Bypass -File .\pwsh-http-proxy.ps1 -Port 18765 -Token "my-secret"
# PS 5.1
powershell -ExecutionPolicy Bypass -File .\pwsh-http-proxy.ps1 -Port 18765 -Token "my-secret"
# 一键（自动选版本）
pwsh -ExecutionPolicy Bypass -File .\pwsh-web-bridge-start.ps1 -Mode http -Port 18765 -Token "my-secret"
```

## HTTP 代理接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/health` | 健康检查，返回 `{ok:true,time}` |
| POST | `/run` | body `{cmd:"process"}`，返回 `{ok,cmd,output,ms}` |

白名单内置：`process` / `hostname` / `ipconfig` / `netadapter`
自定义：`-AllowListFile cmds.txt`（每行 `命令名<TAB>实际命令`）

## 安全

- 只绑 `127.0.0.1`
- `-Token` 非空 → 必须带 `X-Token` 头 / `?token=`
- 只执行白名单命令，不拼接用户输入

## 技能脚本

```
skill_pwsh_web_bridge_http_proxy  which=http|ws|start   # 打印模板源码
```

拿到源码后用 `web_write_file` 写到用户 Windows 挂载目录，再让用户运行。
