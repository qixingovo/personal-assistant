param(
    [ValidateSet('synthetic','real','captured')][string]$Mode = 'synthetic',
    [string]$Cases = '',
    [string]$Device = 'emulator-5556',
    [int]$AdbPort = 5044,
    [string]$Adb = 'C:\Users\Lenovo\Desktop\download\ApkStart-portable\runtime\platform-tools\adb.exe'
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
# Build/install separately. Synthetic mode requires trials/r1-model-fixture.py.
# Real mode uses model settings already configured IN THE TEST DEVICE, up to five main calls.
& $Adb -P $AdbPort -s $Device shell pm list instrumentation | Out-Null
if($LASTEXITCODE -ne 0){ throw 'ADB discovery failed' }
$lines = & $Adb -P $AdbPort -s $Device shell am instrument -w -r -e class ai.pa.android.local.R1AcceptanceTest -e r1Mode $Mode -e r1Cases $(if($Cases){$Cases}else{'mixed-original,mixed-variant-a,mixed-variant-b,simple-chat,inferred-memory'}) 'ai.pa.android.cowork.test/ai.pa.android.local.R1TestRunner'
$exit = $LASTEXITCODE
$report = & $Adb -P $AdbPort -s $Device shell run-as ai.pa.android.cowork cat cache/r1-acceptance-report.json
if($LASTEXITCODE -ne 0){ throw 'Acceptance report unavailable; inspect instrumentation output' }
$parsed = ($report -join "`n") | ConvertFrom-Json
if($parsed.mode -ne $Mode){ throw 'Unexpected report mode' }
$dest = Join-Path $PSScriptRoot "r1-acceptance-$Mode-report.json"
$report | Set-Content -Encoding utf8 $dest
$parsed.cases | Select-Object id,status | Format-Table
Write-Output "Report: $dest"
if($exit -ne 0 -or ($lines -join "`n") -notmatch 'OK \(1 test\)' -or $parsed.failed_cases -gt 0){ exit 1 }
