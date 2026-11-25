$ErrorActionPreference = 'Stop'
$workspace = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$venvPython = Join-Path $workspace 'trials\cowagent-venv\Scripts\python.exe'
$python = if (Test-Path -LiteralPath $venvPython) { $venvPython } else { 'python' }
$env:PYTHONUTF8 = '1'
$env:COWORK_CODING_RUNNER = 'local'

Write-Host '=== 个人助理 Windows 电脑工作台（R6） ===' -ForegroundColor Cyan
if (-not $env:DEEPSEEK_API_KEY -and -not $env:COWORK_LLM_API_KEY) {
  Write-Host '提示：当前未检测到环境变量 DEEPSEEK_API_KEY；若执行需要模型编写代码的任务，请先执行：$env:DEEPSEEK_API_KEY="你的Key"' -ForegroundColor Yellow
}

$p1 = Start-Process -FilePath $python -ArgumentList "`"$(Join-Path $PSScriptRoot 'server.py')`"" -PassThru -NoNewWindow
$p2 = Start-Process -FilePath $python -ArgumentList "`"$(Join-Path $PSScriptRoot 'mobile_gateway.py')`"" -PassThru -NoNewWindow

Start-Sleep -Seconds 2
try {
  $pair = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:9900/api/pair/start' -ContentType 'application/json' -Body '{}'
  Write-Host ''
  Write-Host '请在手机「设置 → 电脑工作台」输入以下信息一键配对（5 分钟内一次有效）：' -ForegroundColor Green
  foreach ($addr in $pair.addresses) {
    Write-Host "  电脑地址：$addr" -ForegroundColor White
  }
  Write-Host "  6 位配对码：$($pair.code)" -ForegroundColor Yellow
  Write-Host ''
  Write-Host '按 Ctrl+C 停止工作台。'
} catch {
  Write-Host "配对码获取失败：$_" -ForegroundColor Red
}

try {
  Wait-Process -Id $p1.Id, $p2.Id
} finally {
  if (-not $p1.HasExited) { Stop-Process -Id $p1.Id -Force -ErrorAction SilentlyContinue }
  if (-not $p2.HasExited) { Stop-Process -Id $p2.Id -Force -ErrorAction SilentlyContinue }
}
