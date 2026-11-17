$ErrorActionPreference = 'Stop'
$workspace = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$python = Join-Path $workspace 'trials\cowagent-venv\Scripts\python.exe'
if (-not (Test-Path -LiteralPath $python)) { throw 'CowAgent Python environment is missing.' }
$env:PYTHONUTF8 = '1'
& $python (Join-Path $PSScriptRoot 'mobile_gateway.py')
exit $LASTEXITCODE
