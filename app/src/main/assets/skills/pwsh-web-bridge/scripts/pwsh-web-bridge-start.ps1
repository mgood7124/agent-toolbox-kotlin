# ============================================================
#  pwsh-web-bridge-start.ps1  —  一键启动（自动选 PS 版本）
#  用法：pwsh -ExecutionPolicy Bypass -File .\pwsh-web-bridge-start.ps1 -Mode http -Port 18765 -Token "my-secret"
#        powershell -ExecutionPolicy Bypass -File .\pwsh-web-bridge-start.ps1 -Mode ws -Port 18766
# ============================================================

param(
    [ValidateSet('http','ws')]
    [string]$Mode = 'http',
    [int]$Port = 0,
    [string]$Token = ''
)

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$ver = $PSVersionTable.PSVersion
$edition = $PSVersionTable.PSEdition
Write-Host ("PowerShell " + $ver + " (" + $edition + ")")

if ($Mode -eq 'http') {
    if (-not $Port) { $Port = 18765 }
    $script = Join-Path $here 'pwsh-http-proxy.ps1'
    $a = @('-ExecutionPolicy','Bypass','-File',$script,'-Port',$Port)
    if ($Token) { $a += @('-Token',$Token) }
} else {
    if (-not $Port) { $Port = 18766 }
    $script = Join-Path $here 'pwsh-ws-terminal.ps1'
    $a = @('-ExecutionPolicy','Bypass','-File',$script,'-Port',$Port)
    if ($Token) { $a += @('-Token',$Token) }
}

if ($edition -eq 'Core') { & pwsh @a } else { & powershell @a }

