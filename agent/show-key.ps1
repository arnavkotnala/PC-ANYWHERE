# Prints the pairing key and relay URL for this PC.
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$vpy = Join-Path $here ".venv\Scripts\python.exe"
if (-not (Test-Path $vpy)) { $vpy = "python" }
& $vpy (Join-Path $here "agent.py") --show-key
