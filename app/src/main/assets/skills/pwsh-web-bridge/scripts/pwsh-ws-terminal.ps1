# ============================================================
#  pwsh-ws-terminal.ps1  —  WebSocket 实时终端（PowerShell 内置 WebSocket）
#  用途：浏览器 <-> 一个持续运行的 pwsh 进程，stdout/stderr 实时回显
#  依赖：无（System.Net.HttpListener + System.Net.WebSockets）
#  用法：pwsh -ExecutionPolicy Bypass -File .\pwsh-ws-terminal.ps1 -Port 18766 -Token "my-secret"
#  安全：只绑定 127.0.0.1；Token 校验；用完即关
#  端口：默认 18766（避开常用端口）；被占用时自动顺延
# ============================================================

param(
    [int]$Port = 18766,
    [string]$Token = "",
    [string]$Bind = "127.0.0.1"   # 默认只绑回环；要外部访问传 0.0.0.0 或本机局域网 IP
)

$ErrorActionPreference = 'Stop'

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
        Write-Host "[ws] 端口 $startPort ~ $($startPort + 19) 都被占用，放弃。" -ForegroundColor Red
        exit 1
    }
    $Port++
}
if ($Port -ne $startPort) {
    Write-Host "[ws] 端口 $startPort 被占用，改用 $Port" -ForegroundColor Yellow
}

$prefix = "http://${Bind}:$Port/"
$listener = New-Object System.Net.HttpListener
$listener.Prefixes.Add($prefix)
$listener.Start()
Write-Host "[ws] listening on $prefix  (token: $(if($Token){'ON'}else{'OFF'}))"

$page = @'
<!doctype html><html><head><meta charset="utf-8"><title>pwsh terminal</title>
<style>
 body{margin:0;background:#111;color:#ddd;font:13px/1.4 Consolas,monospace}
 #out{height:80vh;overflow:auto;padding:8px;white-space:pre-wrap}
 #in{width:100%;box-sizing:border-box;padding:6px;background:#000;color:#0f0;border:0;border-top:1px solid #333}
</style></head><body>
<div id="out"></div>
<input id="in" placeholder="输入命令后回车" autofocus>
<script>
const q = new URLSearchParams(location.search);
const token = q.get('token') || '';
const out = document.getElementById('out');
const inp = document.getElementById('in');
const ws = new WebSocket('ws://' + location.host + '/ws' + (token ? '?token=' + encodeURIComponent(token) : ''));
ws.onmessage = e => { out.textContent += e.data; out.scrollTop = out.scrollHeight; };
ws.onclose = () => { out.textContent += '\n[连接已关闭]\n'; };
inp.addEventListener('keydown', e => {
  if (e.key === 'Enter' && ws.readyState === 1) {
    ws.send(inp.value);
    out.textContent += '\n> ' + inp.value + '\n';
    inp.value = '';
  }
});
</script></body></html>
'@

try {
    while ($listener.IsListening) {
        $ctx = $listener.GetContext()

        if ($ctx.Request.Url.AbsolutePath -eq '/') {
            $buf = [Text.Encoding]::UTF8.GetBytes($page)
            $ctx.Response.ContentType = 'text/html; charset=utf-8'
            $ctx.Response.ContentLength64 = $buf.Length
            $ctx.Response.OutputStream.Write($buf, 0, $buf.Length)
            $ctx.Response.Close()
            continue
        }

        if ($ctx.Request.Url.AbsolutePath -eq '/ws' -and $ctx.Request.IsWebSocketRequest) {
            if ($Token) {
                $got = $ctx.Request.QueryString['token']
                if (-not $got) { $got = $ctx.Request.Headers['X-Token'] }
                if ($got -ne $Token) { $ctx.Response.StatusCode = 401; $ctx.Response.Close(); continue }
            }

            $wsCtx = $ctx.AcceptWebSocketAsync($null).Result
            $ws = $wsCtx.WebSocket

            $psi = New-Object System.Diagnostics.ProcessStartInfo
            $psi.FileName = 'pwsh'
            $psi.Arguments = '-NoProfile -NonInteractive -Command -'
            $psi.RedirectStandardInput = $true
            $psi.RedirectStandardOutput = $true
            $psi.RedirectStandardError = $true
            $psi.UseShellExecute = $false
            $psi.CreateNoWindow = $true
            $proc = [System.Diagnostics.Process]::Start($psi)

            $enc = [Text.Encoding]::UTF8

            $pump = {
                param($reader, $ws, $enc)
                $buf = New-Object char[] 4096
                try {
                    while (($n = $reader.Read($buf, 0, $buf.Length)) -gt 0) {
                        $text = -join $buf[0..($n-1)]
                        $bytes = $enc.GetBytes($text)
                        $seg = New-Object System.ArraySegment[byte] (, $bytes)
                        $ws.SendAsync($seg, [System.Net.WebSockets.WebSocketMessageType]::Text, $false, [Threading.CancellationToken]::None).Wait()
                    }
                } catch { }
            }

            $t1 = [Threading.Tasks.Task]::Run([Action] { & $pump $proc.StandardOutput $ws $enc })
            $t2 = [Threading.Tasks.Task]::Run([Action] { & $pump $proc.StandardError $ws $enc })

            try {
                $rbuf = New-Object byte[] 4096
                while ($ws.State -eq 'Open') {
                    $res = $ws.ReceiveAsync((New-Object System.ArraySegment[byte] (, $rbuf)), [Threading.CancellationToken]::None).Result
                    if ($res.MessageType -eq [System.Net.WebSockets.WebSocketMessageType]::Close) { break }
                    $line = $enc.GetString($rbuf, 0, $res.Count)
                    $proc.StandardInput.WriteLine($line)
                    $proc.StandardInput.Flush()
                }
            } catch { }
            finally {
                try { $proc.StandardInput.Close() } catch { }
                try { $ws.CloseAsync([System.Net.WebSockets.WebSocketCloseStatus]::NormalClosure, 'bye', [Threading.CancellationToken]::None).Wait(2000) } catch { }
                try { if (-not $proc.HasExited) { $proc.Kill() } } catch { }
            }
            continue
        }

        $ctx.Response.StatusCode = 404
        $ctx.Response.Close()
    }
}
finally {
    $listener.Stop()
    $listener.Close()
    Write-Host "[ws] stopped"
}

