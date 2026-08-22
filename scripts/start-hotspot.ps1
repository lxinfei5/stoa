# Starts the Windows Mobile Hotspot, then pins ICS so guests do not steal
# the host's physical NIC from v2rayN "direct".
#
# With a TUN default route, stock tethering shares whatever Windows calls
# "the internet" (often the TUN or the Wi-Fi Direct NIC). auto_detect_interface
# then binds host direct sockets to the hotspot adapter → loop, CN TLS RST.
# After the AP is up this script sets: TUN (else WLAN) = ICS public,
# Wi-Fi Direct = ICS private. Guests NAT onto TUN and follow proxy rules;
# host direct can still bind WLAN.
#
# ICS rebind needs an elevated PowerShell. Tethering itself does not.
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
if (-not $profile) { Write-Output "RESULT: no internet connection profile"; exit 1 }
Write-Output ("sharing profile (WinRT start): " + $profile.ProfileName)

$manager = [Windows.Networking.NetworkOperators.NetworkOperatorTetheringManager]::CreateFromConnectionProfile($profile)

$config = $manager.GetCurrentAccessPointConfiguration()
$config.Ssid = $Ssid
$config.Passphrase = $Passphrase
Await-Action $manager.ConfigureAccessPointAsync($config)
Write-Output "configured: SSID=$Ssid"

if ($manager.TetheringOperationalState -ne 'On') {
    $result = Await-Op $manager.StartTetheringAsync() ([Windows.Networking.NetworkOperators.NetworkOperatorTetheringOperationResult])
    Write-Output ("start status: " + $result.Status)
    if ($result.Status -ne 'Success') {
        Write-Output ("RESULT: failed - " + $result.AdditionalErrorMessage)
        exit 1
    }
} else {
    Write-Output "hotspot already on"
}

$hot = Wait-HotspotAdapter 15
if (-not $hot) {
    Write-Output "RESULT: hotspot radio up but Wi-Fi Direct adapter never appeared"
    exit 1
}
Write-Output ("hotspot nic: " + $hot.Name)

$icsOk = $true
try {
    Set-HotspotUpstream
} catch {
    $icsOk = $false
    Write-Output ("ics: " + $_.Exception.Message)
    if (-not (Test-IsAdmin)) {
        Write-Output "RESULT: hotspot is on, but ICS rebind needs Administrator"
        Write-Output "  re-run: powershell -File scripts/start-hotspot.ps1   (elevated)"
        exit 2
    }
}

Show-IcsState
if ($icsOk) {
    Write-Output "RESULT: hotspot started, ICS pinned"
} else {
    Write-Output "RESULT: hotspot started (WinRT profile already TUN); ICS COM not writable, hotspot NIC metric raised"
}
