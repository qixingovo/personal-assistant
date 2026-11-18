param(
    [string]$Adb = 'adb',
    [string]$Device = 'emulator-5556',
    [int]$AdbPort = 5044,
    [ValidateRange(1, 10)][int]$Repeats = 1,
    [switch]$Integrated,
    [ValidateRange(10, 300)][int]$BootTimeoutSeconds = 120
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
# This runner never installs, clears data, reads model settings or starts a provider.
# Build/install the R1TestRunner APK and start the synthetic host fixture separately.
$health = Invoke-RestMethod 'http://127.0.0.1:9919/health' -TimeoutSec 5
if ($health.ok -ne $true -or $health.synthetic_only -ne $true) {
    throw 'Expected the synthetic-only task fixture on loopback port 9919.'
}
$deadline = (Get-Date).AddSeconds($BootTimeoutSeconds)
do {
    $boot = & $Adb -P $AdbPort -s $Device shell getprop sys.boot_completed 2>$null
    if ($LASTEXITCODE -eq 0 -and ($boot -join '').Trim() -eq '1') { break }
    if ((Get-Date) -ge $deadline) { throw 'Android boot deadline exceeded; no tests started.' }
    Start-Sleep -Seconds 1
} while ($true)
$classes = @('TaskContinuationTest')
$expected = 6
if ($Integrated) {
    $classes += @('PageHeaderNavigationTest', 'ReadableMarkdownTest', 'ChatEventPresentationTest',
        'ChatViewportTest', 'MemoryIntentTest', 'MemoryMergeTest', 'MemoryPresentationTest',
        'ExecutionPolicyTest', 'MainChatProtocolTest', 'BriefingPreferencesTest', 'TodaySearchTest',
        'TaskPresentationTest', 'TodoIndexTest', 'ReaderLayoutTest')
    $expected = 78
    & $Adb -P $AdbPort -s $Device shell input keyevent KEYCODE_WAKEUP | Out-Null
    if ($LASTEXITCODE) { throw 'Device input service is not ready.' }
    & $Adb -P $AdbPort -s $Device shell wm dismiss-keyguard | Out-Null
    if ($LASTEXITCODE) { throw 'Device window service is not ready.' }
}
$classArg = ($classes | ForEach-Object { "ai.pa.android.local.$_" }) -join ','
$runId = (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + [guid]::NewGuid().ToString('N').Substring(0, 8)
$outDir = Join-Path $root "trials/task-regression-$runId"
New-Item -ItemType Directory -Path $outDir | Out-Null
$results = @()
for ($i = 1; $i -le $Repeats; $i++) {
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    # Windows PowerShell wraps native stderr as ErrorRecord. Preserve it as evidence;
    # let the native exit code AND instrumentation summary determine failure.
    $savedPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $output = & $Adb -P $AdbPort -s $Device shell am instrument -w -e class $classArg 'ai.pa.android.cowork.test/ai.pa.android.local.R1TestRunner' 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $savedPreference
    }
    $watch.Stop()
    $text = $output -join "`n"
    $passed = $code -eq 0 -and $text -match "(?m)^OK \($expected tests\)\s*$" -and $text -notmatch 'FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED'
    $output | Set-Content -Encoding utf8 (Join-Path $outDir "round-$i.txt")
    $results += [pscustomobject]@{ round = $i; passed = $passed; expectedTests = $expected; adbExitCode = $code; elapsedMs = $watch.ElapsedMilliseconds }
    [pscustomobject]@{ syntheticOnly = $true; integrated = [bool]$Integrated; requestedRounds = $Repeats; results = $results } |
        ConvertTo-Json -Depth 5 | Set-Content -Encoding utf8 (Join-Path $outDir 'summary.json')
    Write-Output "Round ${i}/${Repeats}: passed=$passed expectedTests=$expected elapsedMs=$($watch.ElapsedMilliseconds)"
    if (-not $passed) {
        Write-Output $text
        throw "Regression failed. Original output retained in $outDir; no automatic retry was made."
    }
}
Write-Output "Evidence: $outDir"
