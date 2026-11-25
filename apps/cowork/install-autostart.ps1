$ErrorActionPreference = 'Stop'
$coworkDir = $PSScriptRoot
$workspace = Split-Path (Split-Path $coworkDir -Parent) -Parent
$venvPythonw = Join-Path $workspace 'trials\cowagent-venv\Scripts\pythonw.exe'
$venvPython = Join-Path $workspace 'trials\cowagent-venv\Scripts\python.exe'
$pyw = if (Test-Path -LiteralPath $venvPythonw) { $venvPythonw } elseif (Test-Path -LiteralPath $venvPython) { $venvPython } else { 'pythonw.exe' }

$startupDir = [Environment]::GetFolderPath('Startup')
$vbsPath = Join-Path $startupDir 'PA-Workbench-DSH.vbs'
$serverPy = Join-Path $coworkDir 'server.py'
$gatewayPy = Join-Path $coworkDir 'mobile_gateway.py'

$vbs = @"
Set sh = CreateObject("WScript.Shell")
sh.Run """$pyw"" ""$serverPy""", 0, False
sh.Run """$pyw"" ""$gatewayPy""", 0, False
"@
[System.IO.File]::WriteAllText($vbsPath, $vbs, [System.Text.Encoding]::Default)
Write-Host "已安装 Windows 开机后台静默自启：$vbsPath" -ForegroundColor Green
Write-Host '正在立即在后台拉起工作台（无黑窗）…' -ForegroundColor Cyan
Start-Process -FilePath 'wscript.exe' -ArgumentList "`"$vbsPath`""
Start-Sleep -Seconds 2
try {
  $h = Invoke-RestMethod -Uri 'http://127.0.0.1:9900/api/health'
  $p = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:9900/api/pair/start' -ContentType 'application/json' -Body '{}'
  Write-Host "后台已就绪！执行引擎：$($h.coding_runner)" -ForegroundColor Green
  foreach ($a in $p.addresses) { Write-Host "  电脑地址：$a" }
  Write-Host "  6 位配对码：$($p.code)" -ForegroundColor Yellow
} catch {
  Write-Host "后台启动中或端口被占用：$_" -ForegroundColor Yellow
}
