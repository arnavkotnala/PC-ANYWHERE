# Runs the RemotePC agent in this console. Ctrl+C stops it.
$ErrorActionPreference = "Stop"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$vpy = Join-Path $here ".venv\Scripts\python.exe"
if (-not (Test-Path $vpy)) {
    Write-Host "Not set up yet. Run:  .\install.ps1" -ForegroundColor Red
    exit 1
}
& $vpy (Join-Path $here "agent.py") @args
