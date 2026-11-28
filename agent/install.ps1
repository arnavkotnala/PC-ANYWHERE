<#
.SYNOPSIS
    One-time setup for the RemotePC agent on this Windows PC.

.DESCRIPTION
    Creates a private virtualenv, installs dependencies, stores the relay URL,
    prints the pairing key to type into the phone app, and optionally registers
    a logon task so the agent comes back by itself after a restart.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File install.ps1 -Server wss://my-relay.onrender.com
#>
param(
    [string]$Server = "",
    [switch]$NoAutostart,
    [switch]$ResetKey
)

$ErrorActionPreference = "Stop"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $here

Write-Host ""
Write-Host "  RemotePC agent setup" -ForegroundColor Cyan
Write-Host "  --------------------" -ForegroundColor Cyan
Write-Host ""

# -- 1. locate Python -------------------------------------------------------
$py = $null
foreach ($candidate in @("py", "python")) {
    $cmd = Get-Command $candidate -ErrorAction SilentlyContinue
    if ($cmd) {
        $ver = & $candidate -c "import sys; print('%d.%d' % sys.version_info[:2])" 2>$null
        if ($LASTEXITCODE -eq 0 -and [version]$ver -ge [version]"3.9") {
            $py = $candidate
            Write-Host "  Python $ver found ($($cmd.Source))"
            break
        }
    }
}
if (-not $py) {
    Write-Host "  Python 3.9+ was not found." -ForegroundColor Red
    Write-Host "  Install it from https://python.org (tick 'Add python.exe to PATH') and run this again."
    exit 1
}

# -- 2. virtualenv ----------------------------------------------------------
$venv = Join-Path $here ".venv"
$vpy = Join-Path $venv "Scripts\python.exe"
$vpyw = Join-Path $venv "Scripts\pythonw.exe"

if (-not (Test-Path $vpy)) {
    Write-Host "  Creating virtualenv..."
    & $py -m venv $venv
    if ($LASTEXITCODE -ne 0) { Write-Host "  venv creation failed." -ForegroundColor Red; exit 1 }
}

Write-Host "  Installing dependencies (this takes a minute)..."
& $vpy -m pip install --upgrade pip --quiet
& $vpy -m pip install -r (Join-Path $here "requirements.txt") --quiet
if ($LASTEXITCODE -ne 0) { Write-Host "  Dependency install failed." -ForegroundColor Red; exit 1 }
Write-Host "  Dependencies OK" -ForegroundColor Green

# -- 3. relay URL -----------------------------------------------------------
if (-not $Server) {
    Write-Host ""
    Write-Host "  Paste the URL of your Render relay service."
    Write-Host "  It looks like: https://remotepc-relay.onrender.com" -ForegroundColor DarkGray
    $Server = Read-Host "  Relay URL"
}
if (-not $Server) { Write-Host "  A relay URL is required." -ForegroundColor Red; exit 1 }

$agentArgs = @((Join-Path $here "agent.py"), "--server", $Server, "--show-key")
if ($ResetKey) { $agentArgs += "--reset-key" }

Write-Host ""
& $vpy @agentArgs
if ($LASTEXITCODE -ne 0) { Write-Host "  Agent configuration failed." -ForegroundColor Red; exit 1 }

# -- 4. autostart -----------------------------------------------------------
if (-not $NoAutostart) {
    $taskName = "RemotePC Agent"
    try {
        # Registered per-user and at Limited run level on purpose: the agent
        # only ever needs the rights of the signed-in desktop it controls.
        $action = New-ScheduledTaskAction -Execute $vpyw `
            -Argument "`"$(Join-Path $here 'agent.py')`"" -WorkingDirectory $here
        $trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
        $settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries `
            -DontStopIfGoingOnBatteries -StartWhenAvailable `
            -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 999 `
            -RestartInterval (New-TimeSpan -Minutes 1)

        Unregister-ScheduledTask -TaskName $taskName -Confirm:$false -ErrorAction SilentlyContinue
        Register-ScheduledTask -TaskName $taskName -Action $action -Trigger $trigger `
            -Settings $settings -Description "Keeps the RemotePC agent running" | Out-Null
        Write-Host "  Autostart registered as scheduled task '$taskName'" -ForegroundColor Green
    } catch {
        Write-Host "  Could not register autostart: $($_.Exception.Message)" -ForegroundColor Yellow
        Write-Host "  The agent still works; just run start.ps1 after each login."
    }
}

Write-Host ""
Write-Host "  Setup complete." -ForegroundColor Green
Write-Host ""
Write-Host "  Start it now with:  .\start.ps1"
Write-Host "  Log file:           $env:APPDATA\RemotePC\agent.log"
Write-Host ""
Write-Host "  For an uninterrupted session, also turn off sleep and lock:" -ForegroundColor Yellow
Write-Host "    Settings > System > Power  ->  Screen and sleep = Never (plugged in)"
Write-Host "    Settings > Accounts > Sign-in options  ->  no lock on wake"
Write-Host "  A locked Windows desktop cannot be controlled by any user-mode agent."
Write-Host ""
