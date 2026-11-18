param(
    [Parameter(Mandatory=$true)][string]$Adb,
    [string]$Serial = 'emulator-5556',
    [int]$Port = 5044,
    [string]$EvidenceDir = (Join-Path $PSScriptRoot '../trials')
)
$ErrorActionPreference = 'Stop'
if ($Serial -notmatch '^emulator-\d+$') { throw 'This synthetic test only runs on an emulator' }
$prefix = 'r2-restore-restart-' + [Guid]::NewGuid().ToString('N')
$evidence = Join-Path $EvidenceDir $prefix
New-Item -ItemType Directory -Path $evidence | Out-Null
$runner = 'ai.pa.android.cowork.test/ai.pa.android.local.R1TestRunner'
$test = 'ai.pa.android.local.RestoreProcessRestartTest'
$seen = [System.Collections.Generic.HashSet[string]]::new()
function Invoke-Step([string]$Id, [string]$Phase, [string]$Expected) {
    $lines = & $Adb -P $Port -s $Serial shell am instrument -w -r -e class $test -e restoreRun $Id -e restorePhase $Phase $runner
    $rc = $LASTEXITCODE
    $lines | Set-Content -Encoding utf8 (Join-Path $evidence "$Id-$Phase.txt")
    $text = $lines -join "`n"
    $pidMatch = [regex]::Match($text, '(?m)^INSTRUMENTATION_STATUS: restorePid=(\d+)\s*$')
    if (!$pidMatch.Success -or !$seen.Add($pidMatch.Groups[1].Value)) { throw "Expected distinct process for $Phase; see $evidence" }
    if ($Expected) {
        if ($text -notmatch "(?m)^INSTRUMENTATION_STATUS: restoreCheckpoint=$Expected\s*$" -or $text -notmatch '(?i)process crashed' -or $text -match 'OK \(') {
            throw "Expected actual process termination at $Expected; see $evidence"
        }
    } else {
        if ($rc -or $text -notmatch '(?m)^INSTRUMENTATION_CODE: -1\s*$' -or $text -notmatch 'OK \(1 test\)') { throw "Verification failed for $Phase; see $evidence" }
    }
    Write-Output "$Phase PID=$($pidMatch.Groups[1].Value) PASS"
}
$rollback = [Guid]::NewGuid().ToString('N')
Invoke-Step $rollback 'before' 'STATE_INSTALLED'
Invoke-Step $rollback 'rollback-discard' 'RESTORED_STATE_DISCARDED'
Invoke-Step $rollback 'rollback-reinstall' 'ORIGINAL_STATE_REINSTALLED'
Invoke-Step $rollback 'verify-rollback' ''
$commit = [Guid]::NewGuid().ToString('N')
Invoke-Step $commit 'after' 'COMMITTED'
Invoke-Step $commit 'verify-commit' ''
Write-Output "Evidence: $evidence"
