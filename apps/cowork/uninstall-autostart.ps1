$ErrorActionPreference = 'Stop'
$startupDir = [Environment]::GetFolderPath('Startup')
$vbsPath = Join-Path $startupDir 'PA-Workbench-DSH.vbs'
if (Test-Path -LiteralPath $vbsPath) {
  Remove-Item -LiteralPath $vbsPath -Force
  Write-Host "已移除开机自启项：$vbsPath" -ForegroundColor Green
} else {
  Write-Host '未检测到已安装的开机自启项。' -ForegroundColor Yellow
}
Get-CimInstance Win32_Process | Where-Object {
  $_.CommandLine -match 'apps\\cowork\\(server|mobile_gateway|relay_worker)\.py'
} | ForEach-Object {
  Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue
  Write-Host "已停止后台工作台进程 PID=$($_.ProcessId)" -ForegroundColor Cyan
}
