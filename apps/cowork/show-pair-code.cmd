@echo off
chcp 65001 >nul
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$h = Invoke-RestMethod -Uri 'http://127.0.0.1:9900/api/health'; $p = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:9900/api/pair/start' -ContentType 'application/json' -Body '{}'; Write-Host ('执行引擎: ' + $h.coding_runner) -ForegroundColor Cyan; foreach($a in $p.addresses){ Write-Host ('电脑地址: ' + $a) }; Write-Host ('6 位配对码: ' + $p.code) -ForegroundColor Yellow"
pause
