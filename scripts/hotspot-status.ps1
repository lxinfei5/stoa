# Reports Mobile Hotspot + ICS share state. Starts the AP (2.4 GHz) when off,
# then pins ICS the same way as start-hotspot.ps1 (TUN public, Direct private).
[CmdletBinding()]
param(
    [string]$Ssid = "Stoa-Share",
    [string]$Passphrase = "stoa-vpn-2026"
)
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
. (Join-Path $here 'hotspot-ics.ps1')

Add-Type -AssemblyName System.Runtime.WindowsRuntime
$asTaskOp = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and
    $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
})[0]
$asTaskAction = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and
    $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncAction'
})[0]
function Await-Op($op, $resultType) {
    $task = $asTaskOp.MakeGenericMethod($resultType).Invoke($null, @($op))
    $task.Wait() | Out-Null
    $task.Result
}
function Await-Action($action) {
    $task = $asTaskAction.Invoke($null, @($action))
    $task.Wait() | Out-Null
}

[Windows.Networking.Connectivity.NetworkInformation, Windows.Networking.Connectivity, ContentType = WindowsRuntime] | Out-Null
[Windows.Networking.NetworkOperators.NetworkOperatorTetheringManager, Windows.Networking.NetworkOperators, ContentType = WindowsRuntime] | Out-Null

$profile = [Windows.Networking.Connectivity.NetworkInformation]::GetInternetConnectionProfile()
$manager = [Windows.Networking.NetworkOperators.NetworkOperatorTetheringManager]::CreateFromConnectionProfile($profile)

Write-Output ("state before: " + $manager.TetheringOperationalState)
Write-Output ("clients: " + $manager.ClientCount)

if ($manager.TetheringOperationalState -ne 'On') {
    $config = $manager.GetCurrentAccessPointConfiguration()
    $config.Ssid = $Ssid
    $config.Passphrase = $Passphrase
    try {
        $config.Band = [Windows.Networking.NetworkOperators.TetheringWiFiBand]::TwoPointFourGigahertz
        Write-Output "band: 2.4 GHz"
    } catch {
        Write-Output "band: not configurable on this OS build"
    }
    Await-Action $manager.ConfigureAccessPointAsync($config)
    $result = Await-Op $manager.StartTetheringAsync() ([Windows.Networking.NetworkOperators.NetworkOperatorTetheringOperationResult])
    Write-Output ("start status: " + $result.Status)
}

Write-Output ("state after: " + $manager.TetheringOperationalState)
Write-Output ("ssid: " + $manager.GetCurrentAccessPointConfiguration().Ssid)

if ($manager.TetheringOperationalState -eq 'On') {
    $null = Wait-HotspotAdapter 10
    try {
        Set-HotspotUpstream
    } catch {
        Write-Output ("ics: " + $_.Exception.Message)
        if (-not (Test-IsAdmin)) {
            Write-Output "ics: rebind skipped (need Administrator)"
        }
    }
}

Show-IcsState
