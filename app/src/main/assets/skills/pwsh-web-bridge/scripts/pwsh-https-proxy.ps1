# ============================================================
#  pwsh-https-proxy.ps1  —  HTTPS 代理 + Web 终端（同一服务、同一端口）
#  用途：
#    GET  /          → Web 页面（浏览器直接访问）
#    GET  /health    → 健康检查
#    POST /run       → 执行白名单命令（JSON）
#    GET  /ws        → WebSocket 实时终端（wss，同一端口）
#  依赖：无（.NET 内置 TcpListener + SslStream + 自签证书）
#  用法：pwsh -ExecutionPolicy Bypass -File .\pwsh-https-proxy.ps1 -Port 18765 -Token "my-secret"
#  安全：默认只绑 127.0.0.1；必须带 X-Token 头（或 ?token=）；只执行白名单命令
# ============================================================

param(
    [int]$Port = 18765,
    [string]$Token = "",
    [string]$AllowListFile = "",
    [string]$Bind = "127.0.0.1",
    [string]$CertPfx = "",
    [string]$CertPwd = "mcp-local-https"   # p12 密码（默认用 App 统一管理的证书）
)

$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path

# ---- 自签证书 ----
function Get-SelfSignedPfx([string]$dir) {
    $pfx = Join-Path $dir "pwsh-web-bridge.pfx"
    if (Test-Path $pfx) { return $pfx }
    Write-Host "[https] 生成自签名证书…" -ForegroundColor Yellow
    $cert = New-SelfSignedCertificate -DnsName "localhost", "127.0.0.1" -CertStoreLocation "Cert:\CurrentUser\My" -NotAfter (Get-Date).AddYears(2) -FriendlyName "pwsh-web-bridge"
    $pwd = ConvertTo-SecureString -String "pwsh-web-bridge" -Force -AsPlainText
    Export-PfxCertificate -Cert $cert -FilePath $pfx -Password $pwd | Out-Null
    return $pfx
}
if (-not $CertPfx) {
    $appPfx = Join-Path $here "pwsh-web-bridge.p12"
    if (Test-Path $appPfx) { $CertPfx = $appPfx } else { $CertPfx = Get-SelfSignedPfx $here; $CertPwd = "pwsh-web-bridge" }
}
$certPwd = ConvertTo-SecureString -String $CertPwd -Force -AsPlainText
$cert = New-Object System.Security.Cryptography.X509Certificates.X509Certificate2($CertPfx, $certPwd)

# ---- 端口避让 ----
function Test-PortFree([int]$p) {
    $l = $null
    try {
        $l = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Parse($Bind), $p)
        $l.Start(); $l.Stop(); return $true
    } catch { return $false }
    finally { if ($l) { try { $l.Stop() } catch { } } }
}
$startPort = $Port; $tries = 0
while (-not (Test-PortFree $Port)) {
    $tries++
    if ($tries -ge 20) { Write-Host "[https] 端口 $startPort ~ $($startPort+19) 都被占用，放弃。" -ForegroundColor Red; exit 1 }
    $Port++
}
if ($Port -ne $startPort) { Write-Host "[https] 端口 $startPort 被占用，改用 $Port" -ForegroundColor Yellow }

# ---- 白名单 ----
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

$listener = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Parse($Bind), $Port)
$listener.Start()
Write-Host ("[https] listening on https://" + $Bind + ":" + $Port + "/  (token: " + $(if($Token){'ON'}else{'OFF'}) + ")")
if ($Bind -ne "127.0.0.1" -and $Bind -ne "localhost") {
    Write-Host "[https] 警告：绑定了非回环地址 $Bind，同网段设备可访问；务必设置 -Token 并在防火墙限制来源 IP。" -ForegroundColor Yellow
}

# ---- Web 页面（GET /）----
$page = @'
<!doctype html><html><head><meta charset="utf-8"><title>pwsh-web-bridge</title>
<style>body{margin:0;background:#111;color:#ddd;font:13px/1.4 Consolas,monospace}
#out{height:70vh;overflow:auto;padding:8px;white-space:pre-wrap}
#in{width:100%;box-sizing:border-box;padding:6px;background:#000;color:#0f0;border:0;border-top:1px solid #333}
.row{display:flex;gap:6px;padding:6px}button{padding:4px 10px;background:#222;color:#7ee787;border:1px solid #333;border-radius:4px}
</style></head><body>
<div id="out">pwsh-web-bridge 已连接（HTTPS）。输入命令回车，或点下面按钮。</div>
<div class="row"><button onclick="run('process')">process</button><button onclick="run('hostname')">hostname</button><button onclick="run('ipconfig')">ipconfig</button><button onclick="run('netadapter')">netadapter</button></div>
<input id="in" placeholder="输入命令后回车" autofocus>
<script>
const q = new URLSearchParams(location.search);
const token = q.get("token") || "";
const out = document.getElementById("out");
const inp = document.getElementById("in");
async function run(cmd) {
  const r = await fetch("/run", { method: "POST", headers: { "Content-Type": "application/json", "X-Token": token }, body: JSON.stringify({ cmd }) });
  const j = await r.json();
  out.textContent += "\n> " + cmd + "\n" + (j.output || j.error || JSON.stringify(j));
  out.scrollTop = out.scrollHeight;
}
inp.addEventListener("keydown", async e => {
  if (e.key === "Enter") { const v = inp.value.trim(); inp.value = ""; if (v) { out.textContent += "\n> " + v; await run(v); } }
});
</script></body></html>
'@

# ---- WebSocket 帧工具（RFC6455）----
function New-WsFrame([byte[]]$payload, [int]$opcode) {
    $len = $payload.Length
    $ms = New-Object System.IO.MemoryStream
    $ms.WriteByte([byte](0x80 -bor $opcode))
    if ($len -lt 126) { $ms.WriteByte([byte]$len) }
    elseif ($len -lt 65536) { $ms.WriteByte(126); $ms.WriteByte([byte](($len -shr 8) -band 0xFF)); $ms.WriteByte([byte]($len -band 0xFF)) }
    else { $ms.WriteByte(127); for ($i = 7; $i -ge 0; $i--) { $ms.WriteByte([byte](($len -shr (8*$i)) -band 0xFF)) } }
    $ms.Write($payload, 0, $len)
    return $ms.ToArray()
}
function Read-WsFrame($stream) {
    $b1 = $stream.ReadByte(); if ($b1 -lt 0) { return $null }
    $b2 = $stream.ReadByte(); if ($b2 -lt 0) { return $null }
    $opcode = $b1 -band 0x0F
    $masked = ($b2 -band 0x80) -ne 0
    $len = $b2 -band 0x7F
    if ($len -eq 126) { $len = ($stream.ReadByte() -shl 8) -bor $stream.ReadByte() }
    elseif ($len -eq 127) { $len = 0; for ($i = 0; $i -lt 8; $i++) { $len = ($len -shl 8) -bor $stream.ReadByte() } }
    $mask = $null
    if ($masked) { $mask = New-Object byte[] 4; $stream.Read($mask, 0, 4) | Out-Null }
    $data = New-Object byte[] $len
    $read = 0
    while ($read -lt $len) { $n = $stream.Read($data, $read, $len - $read); if ($n -le 0) { break }; $read += $n }
    if ($masked) { for ($i = 0; $i -lt $len; $i++) { $data[$i] = $data[$i] -bxor $mask[$i % 4] } }
    return @{ Opcode = $opcode; Data = $data }
}

# ---- HTTP 请求读取 ----
function Read-HttpRequest($stream) {
    $reader = New-Object System.IO.StreamReader($stream, [Text.Encoding]::UTF8, $false, 8192, $true)
    $requestLine = $reader.ReadLine()
    if (-not $requestLine) { return $null }
    $parts = $requestLine -split ' '
    $method = $parts[0]; $path = $parts[1]
    $headers = @{}
    while ($true) {
        $line = $reader.ReadLine()
        if ($null -eq $line -or $line -eq '') { break }
        $i = $line.IndexOf(':')
        if ($i -gt 0) { $headers[$line.Substring(0,$i).Trim().ToLower()] = $line.Substring($i+1).Trim() }
    }
    $body = ""
    if ($headers.ContainsKey('content-length')) {
        $len = [int]$headers['content-length']
        if ($len -gt 0) {
            $buf = New-Object char[] $len
            $read = 0
            while ($read -lt $len) { $n = $reader.Read($buf, $read, $len - $read); if ($n -le 0) { break }; $read += $n }
            $body = -join $buf[0..($read-1)]
        }
    }
    return @{ Method = $method; Path = $path; Headers = $headers; Body = $body }
}

function Send-HttpResponse($stream, [int]$code, [string]$body, [string]$contentType) {
    $bodyBytes = [Text.Encoding]::UTF8.GetBytes($body)
    $head = "HTTP/1.1 $code OK`r`nContent-Type: $contentType`r`nContent-Length: $($bodyBytes.Length)`r`nConnection: close`r`n`r`n"
    $headBytes = [Text.Encoding]::ASCII.GetBytes($head)
    $stream.Write($headBytes, 0, $headBytes.Length)
    $stream.Write($bodyBytes, 0, $bodyBytes.Length)
    $stream.Flush()
}

function Send-Json($stream, [int]$code, [string]$json) { Send-HttpResponse $stream $code $json "application/json; charset=utf-8" }

# ---- WebSocket 会话 ----
function Handle-Ws($ssl, $req) {
    $key = $req.Headers['sec-websocket-key']
    if (-not $key) { Send-Json $ssl 400 '{"error":"no websocket key"}'; return }
    $accept = [Convert]::ToBase64String([Security.Cryptography.SHA1]::Create().ComputeHash([Text.Encoding]::ASCII.GetBytes($key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")))
    $resp = "HTTP/1.1 101 Switching Protocols`r`nUpgrade: websocket`r`nConnection: Upgrade`r`nSec-WebSocket-Accept: $accept`r`n`r`n"
    $rb = [Text.Encoding]::ASCII.GetBytes($resp)
    $ssl.Write($rb, 0, $rb.Length); $ssl.Flush()

    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = "pwsh"
    $psi.Arguments = "-NoProfile -NonInteractive -Command -"
    $psi.RedirectStandardInput = $true; $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true
    $psi.UseShellExecute = $false; $psi.CreateNoWindow = $true
    $proc = [System.Diagnostics.Process]::Start($psi)
    $enc = [Text.Encoding]::UTF8

    $pump = {
        param($reader, $ssl)
        try {
            $buf = New-Object char[] 4096
            while (($n = $reader.Read($buf, 0, $buf.Length)) -gt 0) {
                $text = -join $buf[0..($n-1)]
                $frame = New-WsFrame ($enc.GetBytes($text)) 1
                $ssl.Write($frame, 0, $frame.Length); $ssl.Flush()
            }
        } catch { }
    }
    $t1 = [Threading.Tasks.Task]::Run([Action] { & $pump $proc.StandardOutput $ssl })
    $t2 = [Threading.Tasks.Task]::Run([Action] { & $pump $proc.StandardError $ssl })

    try {
        while ($true) {
            $f = Read-WsFrame $ssl
            if (-not $f) { break }
            if ($f.Opcode -eq 8) { break }
            if ($f.Opcode -eq 1) {
                $line = $enc.GetString($f.Data)
                $proc.StandardInput.WriteLine($line)
                $proc.StandardInput.Flush()
            }
        }
    } catch { }
    finally {
        try { $proc.StandardInput.Close() } catch { }
        try { if (-not $proc.HasExited) { $proc.Kill() } } catch { }
        try { $close = New-WsFrame ([byte[]]@()) 8; $ssl.Write($close, 0, $close.Length); $ssl.Flush() } catch { }
    }
}

try {
    while ($true) {
        $client = $listener.AcceptTcpClient()
        try {
            $ssl = New-Object System.Net.Security.SslStream($client.GetStream(), $false)
            $ssl.AuthenticateAsServer($cert, $false, [System.Security.Authentication.SslProtocols]::Tls12, $false)
            $req = Read-HttpRequest $ssl
            if (-not $req) { $ssl.Close(); $client.Close(); continue }

            # Token 校验（header 或 query）
            if ($Token) {
                $got = $req.Headers['x-token']
                if (-not $got -and $req.Path -match '[?&]token=([^&]+)') { $got = [Uri]::UnescapeDataString($Matches[1]) }
                if ($got -ne $Token) { Send-Json $ssl 401 '{"error":"unauthorized"}'; $ssl.Close(); $client.Close(); continue }
            }

            $pathOnly = ($req.Path -split '\?')[0]

            if ($pathOnly -eq '/' -and $req.Method -eq 'GET') {
                Send-HttpResponse $ssl 200 $page "text/html; charset=utf-8"
            } elseif ($pathOnly -eq '/health') {
                Send-Json $ssl 200 ('{"ok":true,"time":"' + (Get-Date).ToString('o') + '"}')
            } elseif ($pathOnly -eq '/run' -and $req.Method -eq 'POST') {
                $name = $null
                try { $name = ($req.Body | ConvertFrom-Json).cmd } catch { }
                if (-not $name -or -not $allow.ContainsKey($name)) {
                    Send-Json $ssl 400 ('{"error":"unknown command","allowed":' + (@($allow.Keys) | ConvertTo-Json -Compress) + '}')
                } else {
                    $sw = [Diagnostics.Stopwatch]::StartNew()
                    $out = & pwsh -NoProfile -NonInteractive -Command $allow[$name] 2>&1 | Out-String
                    $sw.Stop()
                    $obj = @{ ok = $true; cmd = $name; output = $out; ms = $sw.ElapsedMilliseconds }
                    Send-Json $ssl 200 ($obj | ConvertTo-Json -Depth 6 -Compress)
                }
            } elseif ($pathOnly -eq '/ws' -and $req.Headers['upgrade'] -match 'websocket') {
                Handle-Ws $ssl $req
            } else {
                Send-Json $ssl 404 '{"error":"not found"}'
            }
            $ssl.Close()
        } catch {
            try { $client.Close() } catch { }
        } finally {
            try { $client.Close() } catch { }
        }
    }
} finally {
    $listener.Stop()
    Write-Host "[https] stopped"
}
