$ErrorActionPreference = 'SilentlyContinue'
$url = 'http://127.0.0.1:8765/'

function Test-WorkbenchUp {
    try {
        $r = Invoke-WebRequest -Uri 'http://127.0.0.1:8765/api/health' -UseBasicParsing -TimeoutSec 2
        return ($r.StatusCode -eq 200)
    } catch { return $false }
}

if (-not (Test-WorkbenchUp)) {
    Start-ScheduledTask -TaskName 'PA-Workbench-Relay'
    for ($i = 0; $i -lt 12; $i++) {
        Start-Sleep -Milliseconds 400
        if (Test-WorkbenchUp) { break }
    }
}

$edgeCandidates = @(
    "$env:ProgramFiles (x86)\Microsoft\Edge\Application\msedge.exe",
    "$env:ProgramFiles\Microsoft\Edge\Application\msedge.exe"
)
$chromeCandidates = @(
    "$env:ProgramFiles\Google\Chrome\Application\chrome.exe",
    "$env:ProgramFiles (x86)\Google\Chrome\Application\chrome.exe",
    "$env:LOCALAPPDATA\Google\Chrome\Application\chrome.exe"
)

$browser = ($edgeCandidates + $chromeCandidates) | Where-Object { Test-Path $_ } | Select-Object -First 1
if ($browser) {
    Start-Process -FilePath $browser -ArgumentList "--app=$url"
} else {
    Start-Process $url
}
