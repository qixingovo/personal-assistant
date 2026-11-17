$ErrorActionPreference = 'Stop'
$workspace = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$python = Join-Path $workspace 'trials\cowagent-venv\Scripts\python.exe'
if (-not (Test-Path -LiteralPath $python)) { throw 'CowAgent trial Python environment is missing.' }
$env:PYTHONUTF8 = '1'
$env:PYTHONIOENCODING = 'utf-8'
& $python (Join-Path $PSScriptRoot 'server.py')
exit $LASTEXITCODE
