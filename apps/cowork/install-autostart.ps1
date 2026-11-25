$ErrorActionPreference = 'Stop'
$coworkDir = $PSScriptRoot
$workspace = Split-Path (Split-Path $coworkDir -Parent) -Parent
$venvPython = Join-Path $workspace 'trials\cowagent-venv\Scripts\python.exe'
$py = if (Test-Path -LiteralPath $venvPython) { $venvPython } else { 'python.exe' }

$startupDir = [Environment]::GetFolderPath('Startup')
$vbsPath = Join-Path $startupDir 'PA-Workbench-DSH.vbs'
$serverPy = Join-Path $coworkDir 'server.py'
$gatewayPy = Join-Path $coworkDir 'mobile_gateway.py'
$relayPy = Join-Path $coworkDir 'relay_worker.py'

# Use python.exe (not pythonw.exe) with WScript windowStyle=0 so uvicorn has valid stdio while staying 100% windowless.
$vbs = @"
Set sh = CreateObject("WScript.Shell")
sh.Run """$py"" ""$serverPy""", 0, False
sh.Run """$py"" ""$gatewayPy""", 0, False
sh.Run """$py"" ""$relayPy"" daemon", 0, False
"@
[System.IO.File]::WriteAllText($vbsPath, $vbs, [System.Text.Encoding]::Default)
Write-Host "已安装 Windows 开机后台静默自启：$vbsPath" -ForegroundColor Green
Write-Host '正在立即在后台拉起工作台（无黑窗）…' -ForegroundColor Cyan
Start-Process -FilePath 'wscript.exe' -ArgumentList "`"$vbsPath`""
$ok = $false
for ($i = 0; $i -lt 15; $i++) {
  Start-Sleep -Seconds 1
  try {
    $h = Invoke-RestMethod -Uri 'http://127.0.0.1:9900/api/health' -TimeoutSec 3
    $p = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:9900/api/pair/start' -ContentType 'application/json' -Body '{}' -TimeoutSec 3
    Write-Host "后台已就绪！执行引擎：$($h.coding_runner)（$($h.isolation)）" -ForegroundColor Green
    foreach ($a in $p.addresses) { Write-Host "  电脑地址：$a" }
    Write-Host "  6 位配对码：$($p.code)" -ForegroundColor Yellow
    $ok = $true
    break
  } catch {}
}
if (-not $ok) {
  Write-Host '后台启动超时，请检查端口 9900/9901 或运行 start-workbench.ps1 查看详细输出。' -ForegroundColor Red
  exit 1
}
