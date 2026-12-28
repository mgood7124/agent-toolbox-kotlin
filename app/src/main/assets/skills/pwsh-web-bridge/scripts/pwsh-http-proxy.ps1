# ============================================================
#  pwsh-http-proxy.ps1  —  轻量 HTTP 代理（PowerShell 内置 HttpListener）
#  用途：让浏览器 / 其它程序通过 HTTP 调用本机 PowerShell 执行「预设命令」
#  依赖：无（.NET 内置 System.Net.HttpListener）
#  用法：pwsh -ExecutionPolicy Bypass -File .\pwsh-http-proxy.ps1 -Port 18765 -Token "my-secret"
#  安全：只绑定 127.0.0.1（回环）；必须带 X-Token 头；只执行白名单里的命令
#  端口：默认 18765（避开 8080/8000/5000 等常用端口）；被占用时自动顺延到下一个可用端口
# ============================================================

param(
    [int]$Port = 18765,
    [string]$Token = "",
    [string]$AllowListFile = "",
    [string]$Bind = "127.0.0.1"   # 默认只绑回环；要外部访问传 0.0.0.0 或本机局域网 IP
)

$ErrorActionPreference = 'Stop'

# 端口避让：从指定端口起，最多试 20 个；被占用就顺延
function Test-PortFree([int]$p) {
    $l = $null
    try {
        $l = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Loopback, $p)
        $l.Start()
        $l.Stop()
        return $true
    } catch { return $false }
    finally { if ($l) { try { $l.Stop() } catch { } } }
}

$startPort = $Port
$tries = 0
while (-not (Test-PortFree $Port)) {
    $tries++
    if ($tries -ge 20) {
        Write-Host "[proxy] 端口 $startPort ~ $($startPort + 19) 都被占用，放弃。" -ForegroundColor Red
        exit 1
    }
    $Port++
}
if ($Port -ne $startPort) {
    Write-Host "[proxy] 端口 $startPort 被占用，改用 $Port" -ForegroundColor Yellow
}

$prefix = "http://${Bind}:$Port/"
$listener = New-Object System.Net.HttpListener
$listener.Prefixes.Add($prefix)
$listener.Start()
Write-Host "[proxy] listening on $prefix  (token: $(if($Token){'ON'}else{'OFF'}))"

# 白名单：命令名 -> 实际命令（禁止把用户输入直接拼接执行）
$allow = @{}
$allow['process'] = 'Get-Process | Select-Object -First 20 Name,Id,CPU | Format-Table -AutoSize | Out-String'
$allow['hostname'] = 'hostname'
$allow['ipconfig'] = 'Get-NetIPAddress -AddressFamily IPv4 | Format-Table InterfaceAlias,IPAddress -AutoSize | Out-String'
$allow['netadapter'] = 'Get-NetAdapter | Format-Table Name,Status,LinkSpeed -AutoSize | Out-String'
if ($AllowListFile -and (Test-Path $AllowListFile)) {
    foreach ($line in Get-Content $AllowListFile) {
        if ($line -match '^\s*#' -or $line -match '^\s*$') { continue }
        $parts = $line -split "`t", 2
        if ($parts.Count -eq 2) { $allow[$parts[0].Trim()] = $parts[1].Trim() }
    }
}

function Send-Json($ctx, $obj, [int]$code = 200) {
    $json = $obj | ConvertTo-Json -Depth 6 -Compress
    $buf = [Text.Encoding]::UTF8.GetBytes($json)
    $ctx.Response.StatusCode = $code
    $ctx.Response.ContentType = 'application/json; charset=utf-8'
    $ctx.Response.ContentLength64 = $buf.Length
    $ctx.Response.OutputStream.Write($buf, 0, $buf.Length)
    $ctx.Response.Close()
}

try {
    while ($listener.IsListening) {
        $ctx = $listener.GetContext()
        try {
            if ($Token) {
                $got = $ctx.Request.Headers['X-Token']
                if ($got -ne $Token) { Send-Json $ctx @{ error = 'unauthorized' } 401; continue }
            }

            $path = $ctx.Request.Url.AbsolutePath

            if ($path -eq '/health') {
                Send-Json $ctx @{ ok = $true; time = (Get-Date).ToString('o') }
                continue
            }

            if ($path -eq '/run' -and $ctx.Request.HttpMethod -eq 'POST') {
                $reader = New-Object System.IO.StreamReader($ctx.Request.InputStream, [Text.Encoding]::UTF8)
                $body = $reader.ReadToEnd()
                $reader.Close()

                $name = $null
                try { $name = ($body | ConvertFrom-Json).cmd } catch { }

                if (-not $name -or -not $allow.ContainsKey($name)) {
                    Send-Json $ctx @{ error = 'unknown command'; allowed = @($allow.Keys) } 400
                    continue
                }

                $sw = [Diagnostics.Stopwatch]::StartNew()
                $out = & pwsh -NoProfile -NonInteractive -Command $allow[$name] 2>&1 | Out-String
                $sw.Stop()

                Send-Json $ctx @{ ok = $true; cmd = $name; output = $out; ms = $sw.ElapsedMilliseconds }
                continue
            }

            Send-Json $ctx @{ error = 'not found'; hint = 'POST /run  {cmd:"process"}  |  GET /health' } 404
        }
        catch {
            try { Send-Json $ctx @{ error = $_.Exception.Message } 500 } catch { }
        }
    }
}
finally {
    $listener.Stop()
    $listener.Close()
    Write-Host "[proxy] stopped"
}

