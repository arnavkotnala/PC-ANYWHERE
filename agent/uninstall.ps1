# Removes the logon task and the stored pairing key / config.
param([switch]$KeepConfig)
$taskName = "RemotePC Agent"
Unregister-ScheduledTask -TaskName $taskName -Confirm:$false -ErrorAction SilentlyContinue
Write-Host "Autostart task removed."
Get-CimInstance Win32_Process -Filter "Name='python.exe' OR Name='pythonw.exe'" |
    Where-Object { $_.CommandLine -like '*agent.py*' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Write-Host "Running agent stopped."
if (-not $KeepConfig) {
    $cfg = Join-Path $env:APPDATA "RemotePC"
    if (Test-Path $cfg) { Remove-Item -Recurse -Force $cfg; Write-Host "Config and pairing key deleted." }
}
