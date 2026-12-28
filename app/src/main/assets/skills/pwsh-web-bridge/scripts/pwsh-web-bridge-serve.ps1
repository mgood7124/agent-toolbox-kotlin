# ============================================================
#  pwsh-web-bridge-serve.ps1  —  一键启动 + 打印本机地址（给 agent 用）
#  默认 HTTPS（不明文传输）。
#  用法：pwsh -ExecutionPolicy Bypass -File .\pwsh-web-bridge-serve.ps1 -Token "my-secret"
#        pwsh -ExecutionPolicy Bypass -File .\pwsh-web-bridge-serve.ps1 -Token "my-secret" -Bind 0.0.0.0
#        pwsh -ExecutionPolicy Bypass -File .\pwsh-web-bridge-serve.ps1 -Mode ws -Token "my-secret"
#  安全：默认只绑 127.0.0.1；要 agent 远程调必须 -Bind 0.0.0.0 或本机局域网 IP + Token。
# ============================================================

param(
    [ValidateSet('https','http','ws')]
    [string]$Mode = 'https',
    [int]$Port = 0,
    [string]$Token = '',
    [string]$Bind = '127.0.0.1',
    [string]$AllowListFile = ''
)

$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path

$lanIps = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
    Where-Object { $_.IPAddress -notmatch '^(127\.|169\.254\.)' } |
    Select-Object -ExpandProperty IPAddress

if ($Mode -eq 'https') {
    if (-not $Port) { $Port = 18765 }
    $script = Join-Path $here 'pwsh-https-proxy.ps1'
    $a = @('-ExecutionPolicy','Bypass','-File',$script,'-Port',$Port,'-Bind',$Bind)
    if ($Token) { $a += @('-Token',$Token) }
    if ($AllowListFile) { $a += @('-AllowListFile',$AllowListFile) }
    $scheme = 'https'
} elseif ($Mode -eq 'http') {
    if (-not $Port) { $Port = 18765 }
    $script = Join-Path $here 'pwsh-http-proxy.ps1'
    $a = @('-ExecutionPolicy','Bypass','-File',$script,'-Port',$Port,'-Bind',$Bind)
    if ($Token) { $a += @('-Token',$Token) }
    if ($AllowListFile) { $a += @('-AllowListFile',$AllowListFile) }
    $scheme = 'http'
} else {
    if (-not $Port) { $Port = 18766 }
    $script = Join-Path $here 'pwsh-ws-terminal.ps1'
    $a = @('-ExecutionPolicy','Bypass','-File',$script,'-Port',$Port,'-Bind',$Bind)
    if ($Token) { $a += @('-Token',$Token) }
    $scheme = 'ws'
}

Write-Host ""
Write-Host "===== pwsh-web-bridge =====" -ForegroundColor Cyan
Write-Host "模式: $Mode   绑定: $Bind   端口: $Port"
if ($Token) { Write-Host ("Token: " + $Token) -ForegroundColor Green }
else { Write-Host "Token: OFF（不安全，建议设置 -Token）" -ForegroundColor Yellow }
Write-Host "本机局域网 IP:" -ForegroundColor Cyan
foreach ($ip in $lanIps) { Write-Host ("  " + $scheme + "://" + $ip + ":" + $Port + "/") }
Write-Host "本机回环:" -ForegroundColor Cyan
Write-Host ("  " + $scheme + "://127.0.0.1:" + $Port + "/")
Write-Host ""
if ($Token) {
    Write-Host "把下面这几行贴给 agent（或自己用）:" -ForegroundColor Yellow
    foreach ($ip in $lanIps) {
        Write-Host ("  URL:   " + $scheme + "://" + $ip + ":" + $Port + "/run")
    }
    Write-Host ("  Token: " + $Token)
    Write-Host "  Body:  {\"cmd\":\"process\"}"
    Write-Host ""
}
if ($scheme -eq 'https') {
    Write-Host "注意：自签证书，浏览器首次访问需点「继续前往」；curl 加 -k。" -ForegroundColor Yellow
}
Write-Host "启动中…（Ctrl+C 停止）" -ForegroundColor DarkGray
if ($PSVersionTable.PSEdition -eq 'Core') { & pwsh @a } else { & powershell @a }
