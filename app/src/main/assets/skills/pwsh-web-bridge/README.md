# pwsh-web-bridge — 用 PowerShell 内置能力起本地 Web 服务，桥接浏览器与终端

不装任何第三方软件（不要 Node.js、不要 pip 包），只用 PowerShell 自带的 .NET：
`System.Net.HttpListener`（HTTP）与 `System.Net.WebSockets`（WebSocket）。
两条路径：

| 路径 | 用途 | 手感 |
|---|---|---|
| **HTTP 代理**（`pwsh-http-proxy.ps1`） | 浏览器 `fetch` 调本机 PowerShell 执行**白名单预设命令** | 简单、安全、只跑预设命令 |
| **WebSocket 终端**（`pwsh-ws-terminal.ps1`） | 浏览器连一个**持续运行的 pwsh 进程**，实时回显 | 交互式终端手感 |

---

## 一、怎么用（给用户的操作步骤）

### 方式 A：HTTP 代理（推荐先试这个）

1. 把 `pwsh-http-proxy.ps1` 放到 Windows 上任意目录（如桌面）。
2. 打开 PowerShell，运行：

```powershell
pwsh -ExecutionPolicy Bypass -File .\pwsh-http-proxy.ps1 -Port 18765 -Token "my-secret"
```

   > PS 5.1 用 `powershell` 代替 `pwsh`（两者都能跑，脚本无版本专属语法）。

3. 浏览器 / 其它程序调：

```javascript
// 健康检查
fetch('http://127.0.0.1:18765/health').then(r => r.json()).then(console.log)

// 执行白名单命令（必须带 X-Token）
fetch('http://127.0.0.1:18765/run', {
  method: 'POST',
  headers: { 'Content-Type': 'application/json', 'X-Token': 'my-secret' },
  body: JSON.stringify({ cmd: 'process' })
}).then(r => r.json()).then(j => console.log(j.output))
```

内置白名单命令：`process`、`hostname`、`ipconfig`、`netadapter`。
要加自己的命令，用 `-AllowListFile cmds.txt`（每行 `命令名<TAB>实际命令`）。

### 方式 B：WebSocket 实时终端

```powershell
pwsh -ExecutionPolicy Bypass -File .\pwsh-ws-terminal.ps1 -Port 18766 -Token "my-secret"
```

浏览器打开 `http://127.0.0.1:18766/?token=my-secret`，在输入框敲命令回车，输出实时回显。

### 方式 C：一键启动（自动选 PS 版本）

```powershell
pwsh -ExecutionPolicy Bypass -File .\pwsh-web-bridge-start.ps1 -Mode http -Port 18765 -Token "my-secret"
```

---

## 二、安全底线（不安装 ≠ 无风险）

1. **只绑 127.0.0.1（回环）**：脚本里写死 `http://127.0.0.1:<port>/`，不监听 0.0.0.0。
   任何监听 0.0.0.0 或局域网 IP 的方案，等于把 Shell 暴露给同网络的其他设备。
2. **Token 校验**：`-Token` 非空时，所有请求必须带 `X-Token` 头（HTTP）或 `?token=`（WS），否则 401。
3. **命令白名单**：HTTP 代理**只执行白名单里的命令**，绝不把用户输入直接拼接进 `Invoke-Expression` / `-Command`。
4. **用完即关**：浏览器终端适合临时、受控任务，不建议长期后台运行一个可远程写入的 Shell 会话。

---

## 三、脚本清单

| 文件 | 说明 |
|---|---|
| `scripts/pwsh-http-proxy.ps1` | HTTP 代理（HttpListener + 白名单 + Token） |
| `scripts/pwsh-ws-terminal.ps1` | WebSocket 实时终端（HttpListener WebSocket 升级 + pwsh 子进程） |
| `scripts/pwsh-web-bridge-start.ps1` | 一键启动（自动判断 PS 5.1 / 7） |
| `scripts/show.sh` | 技能脚本：把模板源码打印出来（供 agent 用 web_write_file 写到用户目录） |

---

## 四、给 agent 的用法（配合 web 工具）

技能脚本在 PRoot（安卓侧）里跑，**看不到 Windows 挂载目录**（那是浏览器 File System Access 句柄）。
所以流程是：

1. 调 `skill_pwsh_web_bridge_http_proxy`（`which=http`）拿到 .ps1 源码文本；
2. 用 `web_write_file` 把它写到用户挂载目录（相对路径，如 `pwsh-http-proxy.ps1`）；
3. 告诉用户在 Windows 上运行哪条命令（见「一、怎么用」）。

> 注意：`web_write_file` 写出的文件是**无 BOM 的 UTF-8**。PowerShell 5.1 会按 GBK 读中文导致乱码。
> 模板里中文只在注释里，乱码不影响执行；若要中文输出正常，建议用户在 PS 7（`pwsh`）下运行，或自行加 BOM。

---

## 五、常见问题

- **端口被占用**：换 `-Port`。
- **HttpListener 拒绝访问（Access denied）**：Windows 上监听 `http://127.0.0.1:port/` 一般不需要管理员；
  若报错，用管理员 PowerShell 运行，或 `netsh http add urlacl url=http://127.0.0.1:18765/ user=Everyone`。
- **PS 5.1 跑 `pwsh` 命令不存在**：脚本里 HTTP 代理用 `& pwsh` 执行白名单命令，PS 5.1 机器上没装 PS 7 会失败。
  把脚本里 `& pwsh` 改成 `& powershell` 即可。
- **防火墙**：只绑回环，不需要放行入站。

---

## 六、端到端链路（agent 执行 Windows 命令的完整流程）

目标：**agent（另一台设备）能调 Windows 上的 PowerShell 执行白名单命令。**

### 链路图

```
① agent 调 skill_pwsh_web_bridge_http_proxy(which=serve)   → 拿到 .ps1 源码
② agent 用 web_write_file 写到用户挂载目录（= Windows 上的目录）
③ 用户在 Windows 跑：pwsh -ExecutionPolicy Bypass -File .\pwsh-web-bridge-serve.ps1 -Token "xxx" -Bind 0.0.0.0
   → 脚本打印本机局域网 IP + 端口 + Token
④ agent 用 http_request 打 http://<Windows局域网IP>:<端口>/run（带 X-Token）
   → Windows 执行白名单命令，返回 JSON
```

### 前提（缺一不可）

1. **技能已注册**：技能页刷新（rescanSkills）后 `skill_pwsh_web_bridge_http_proxy` 才在工具列表里。
2. **挂载通道可用**：`web_write_file` 能写（浏览器侧 Web 服务/事件流在线）。
3. **网络互通**：agent 所在设备与 Windows 同网段、能 ping 通。
4. **Windows 防火墙放行**入站端口（18765），最好只放行 agent 的 IP。
5. **Token 非空**（`-Token`），否则任何同网段设备都能调。

### 第 ③ 步：Windows 上跑（打印地址给 agent）

```powershell
pwsh -ExecutionPolicy Bypass -File .\pwsh-web-bridge-serve.ps1 -Token "my-secret" -Bind 0.0.0.0
```

输出会打印：

```
模式: http   绑定: 0.0.0.0   端口: 18765
Token: ON
本机局域网 IP:
  http://192.168.71.215:18765/
agent 调用示例（另一台设备）:
  POST http://<本机IP>:18765/run
  Header: X-Token: my-secret
  Body: {"cmd":"process"}
```

### 第 ④ 步：agent 侧调用（等价于 tools.http_request）

```js
const r = tools.http_request({
  url: "http://192.168.71.215:18765/run",
  method: "POST",
  headers: { "Content-Type": "application/json", "X-Token": "my-secret" },
  body: { cmd: "process" },
  timeout_sec: 10
});
// r = {"ok":true,"cmd":"process","output":"...","ms":123}
```

### 加自己的命令

写 `cmds.txt`（每行 `命令名<TAB>实际命令`），启动时加 `-AllowListFile cmds.txt`：

```
mycmd	Get-ChildItem C:\Users\ADMIN\Desktop | Format-Table | Out-String
```

### 安全（绑外网时必读）

- 默认 `-Bind 127.0.0.1`（只有 Windows 本机能调）。**要 agent 远程调必须显式 `-Bind 0.0.0.0` 或本机局域网 IP**。
- `-Bind` 非回环时脚本会打印黄色警告。
- **必须设 `-Token`**；防火墙最好只放行 agent 的 IP。
- 用完 Ctrl+C 关掉服务（不要长期后台跑）。


---

## 七、HTTPS（默认，不明文传输）

**默认就是 HTTPS**（`pwsh-https-proxy.ps1`）。全程 TLS，Token 和命令都不明文。

```powershell
pwsh -ExecutionPolicy Bypass -File .\pwsh-web-bridge-serve.ps1 -Token "my-secret"
```

首次运行会自动生成自签名证书（`Cert:\CurrentUser\My`，CN=localhost），导出 pfx 到脚本目录。

客户端注意：
- 浏览器首次访问：点「继续前往」（自签证书）
- curl：加 `-k`
- agent（http_request）：自签证书需跳过校验，或把证书导入信任库

要明文 HTTP（不推荐，仅调试）：`-Mode http`。
要 WS 终端：`-Mode ws`（ws 是明文，仅本机调试用；生产请用 https 模式）。

---

## 八、Web 访问（同一个服务、同一个端口）

HTTPS 服务（`pwsh-https-proxy.ps1`）**同时提供 Web 页面和 WebSocket 终端**，不用另起服务：

| 路径 | 用途 |
|---|---|
| `GET /` | Web 页面（浏览器打开，带按钮 + 输入框，调 /run） |
| `GET /health` | 健康检查 |
| `POST /run` | 执行白名单命令（JSON） |
| `GET /ws` | WebSocket 实时终端（wss，同一端口） |

浏览器打开：`https://127.0.0.1:18765/?token=my-secret`

页面里点按钮或输入命令回车，就是调 `/run`（白名单命令）。
WebSocket 终端走同一端口的 `/ws`（wss）。

> 注意：`pwsh-ws-terminal.ps1`（独立 ws 服务）仍保留，但**推荐用 https 服务的 /ws**，因为它是 wss 加密的。

---

## 九、证书统一由本设备（安卓）管理

**一份证书，两台机器共用**：

| 服务 | 证书 |
|---|---|
| 安卓 App 的 Web 访问（8693） | `filesDir/web_https_keystore.p12` |
| Windows 的 pwsh-web-bridge（18765） | `scripts/pwsh-web-bridge.p12`（同一份的副本） |

证书信息：

- 主体（证书真实值）：`CN=2410DPN6CC MCP Web, O=mcp, C=CN`
- 有效期：见实际证书（重新生成后更新）
- SHA-256 指纹：见实际证书（重新生成后更新）
- 密码：`mcp-local-https`（p12 密码，脚本里默认值）
- SAN：localhost / 127.0.0.1 / 0.0.0.0 / 本机各网卡 IP

### 用法

Windows 上把 `pwsh-web-bridge.p12` 放到脚本同目录，直接跑：

```powershell
pwsh -ExecutionPolicy Bypass -File .\pwsh-https-proxy.ps1 -Port 18765 -Token "my-secret"
```

脚本会**优先用同目录的 `pwsh-web-bridge.p12`**（App 统一管理的那份），找不到才自己生成自签证书。

### 为什么这样更安全

- 只有一份私钥（在本设备），Windows 用的是副本；不用在 Windows 上另生成一套证书，减少信任点。
- 客户端只需信任**一张证书**（指纹一样），浏览器/agent 各点一次「继续前往」即可。
- 传输：p12 本身有密码保护（`mcp-local-https`），即使文件被看到也解不开私钥。

### 注意

- 私钥跨设备了 —— 如果 Windows 机器不可信，这份 p12 要当敏感文件处理（用完可删）。
- 换证书：安卓 App 设置页点「重新生成证书」后，要**重新复制** p12 到 Windows 脚本目录。
