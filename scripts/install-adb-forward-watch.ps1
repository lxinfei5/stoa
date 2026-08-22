# Install or remove a current-user watcher that re-applies
# `adb forward tcp:1080 tcp:1080` whenever a phone is online.
# Uses HKCU Run (no admin). Unregister-ScheduledTask is best-effort leftover cleanup.
[CmdletBinding()]
param(
    [switch]$Uninstall
)
$ErrorActionPreference = 'Stop'
$taskName = 'Stoa-AdbForward-Watch'
$runName = 'StoaAdbForwardWatch'
$watch = Join-Path (Split-Path -Parent $MyInvocation.MyCommand.Path) 'watch-adb-forward.ps1'
$ps = "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe"
$arg = "-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$watch`""
$runValue = "`"$ps`" $arg"

function Stop-Watchers {
    Get-CimInstance Win32_Process -Filter "Name='powershell.exe' OR Name='pwsh.exe'" -ErrorAction SilentlyContinue |
        Where-Object { $_.CommandLine -and $_.CommandLine -like '*watch-adb-forward.ps1*' } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
}

if ($Uninstall) {
    Remove-ItemProperty -Path 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run' -Name $runName -ErrorAction SilentlyContinue
    Unregister-ScheduledTask -TaskName $taskName -Confirm:$false -ErrorAction SilentlyContinue
    Stop-Watchers
    Write-Output "RESULT: uninstalled $runName"
    exit 0
}

if (-not (Test-Path $watch)) { throw "missing $watch" }

New-ItemProperty -Path 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run' -Name $runName -Value $runValue -PropertyType String -Force | Out-Null
Unregister-ScheduledTask -TaskName $taskName -Confirm:$false -ErrorAction SilentlyContinue

Stop-Watchers
Start-Process -FilePath $ps -ArgumentList $arg -WindowStyle Hidden

Start-Sleep -Seconds 2
$alive = Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -and $_.CommandLine -like '*watch-adb-forward.ps1*' }
Write-Output ("run_key: HKCU\\...\\Run\\$runName")
Write-Output ("watch_pid: " + (($alive | Select-Object -First 1).ProcessId))
Write-Output ("log: " + (Join-Path $env:LOCALAPPDATA 'stoa\adb-forward-watch.log'))
Write-Output "RESULT: installed and started"
