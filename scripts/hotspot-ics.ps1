# ICS helpers for the Mobile Hotspot scripts.
# Windows tethering shares whichever profile it thinks is "the internet".
# With a v2rayN/sing-box TUN as default route that profile is the TUN, and
# auto_detect_interface then binds "direct" to the hotspot NIC — a loop.
# Pin ICS explicitly: TUN (or WLAN if no TUN) = public, Wi-Fi Direct = private.

function Test-IsAdmin {
    $id = [Security.Principal.WindowsIdentity]::GetCurrent()
    ([Security.Principal.WindowsPrincipal]$id).IsInRole(
        [Security.Principal.WindowsBuiltInRole]::Administrator)
}

function Get-TunAdapter {
    Get-NetAdapter -ErrorAction SilentlyContinue | Where-Object {
        $_.Name -match 'tun' -or
        $_.InterfaceDescription -match 'Wintun|Xray Tunnel|sing-tun|Meta Tunnel|Clash|mihomo'
    } | Select-Object -First 1
}

function Get-HotspotAdapter {
    $byIp = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
        Where-Object { $_.IPAddress -eq '192.168.137.1' } |
        Select-Object -First 1
    if ($byIp) {
        $n = Get-NetAdapter -InterfaceIndex $byIp.InterfaceIndex -ErrorAction SilentlyContinue
        if ($n) { return $n }
    }
    Get-NetAdapter -ErrorAction SilentlyContinue | Where-Object {
        $_.Status -eq 'Up' -and $_.InterfaceDescription -match 'Wi-Fi Direct Virtual Adapter'
    } | Select-Object -First 1
}

function Get-WlanAdapter {
    Get-NetAdapter -ErrorAction SilentlyContinue | Where-Object {
        $_.Status -eq 'Up' -and (
            $_.Name -eq 'WLAN' -or
            $_.InterfaceDescription -match 'Wireless|Wi-Fi' -and
            $_.InterfaceDescription -notmatch 'Direct|Virtual|Hotspot|Tethering'
        )
    } | Select-Object -First 1
}

function Get-IcsRows {
    $share = New-Object -ComObject HNetCfg.HNetShare
    $rows = @()
    foreach ($conn in $share.EnumEveryConnection) {
        $props = $share.NetConnectionProps.Invoke($conn)
        $cfg = $share.INetSharingConfigurationForINetConnection.Invoke($conn)
        $rows += [pscustomobject]@{
            Conn            = $conn
            Cfg             = $cfg
            Name            = [string]$props.Name
            Device          = [string]$props.DeviceName
            Guid            = ([string]$props.Guid).Trim('{}')
            SharingEnabled  = [bool]$cfg.SharingEnabled
            SharingType     = [int]$cfg.SharingConnectionType # 0 public, 1 private
        }
    }
    $rows
}

function Find-IcsRow([object[]]$rows, $adapter) {
    if (-not $adapter) { return $null }
    $guid = ([string]$adapter.InterfaceGuid).Trim('{}')
    $rows | Where-Object { $_.Guid -eq $guid } | Select-Object -First 1
}

function Disable-AllIcs([object[]]$rows) {
    foreach ($row in $rows) {
        if ($row.SharingEnabled) {
            $row.Cfg.DisableSharing()
            Write-Output ("ics: disabled sharing on " + $row.Name)
        }
    }
}

function Get-FreshIcsRow($adapter) {
    Find-IcsRow @(Get-IcsRows) $adapter
}

# Public = internet source (what ICS NATs onto). Private = hotspot LAN.
# Re-fetch COM objects after DisableSharing: the previous INetSharingConfiguration
# is stale (HRESULT 0x80040201 / CONNECT_E_NOCONNECTION).
function Enable-IcsPair($publicAdapter, $privateAdapter) {
    if (-not $publicAdapter) { throw "no public (internet) adapter" }
    if (-not $privateAdapter) { throw "no private (hotspot) adapter" }

    $pub = Get-FreshIcsRow $publicAdapter
    $prv = Get-FreshIcsRow $privateAdapter
    if (-not $pub) { throw "ICS does not see public adapter $($publicAdapter.Name)" }
    if (-not $prv) { throw "ICS does not see private adapter $($privateAdapter.Name)" }

    if ($pub.SharingEnabled -and $pub.SharingType -eq 0 -and
        $prv.SharingEnabled -and $prv.SharingType -eq 1) {
        Write-Output ("ics: already pinned  public=" + $pub.Name + "  private=" + $prv.Name)
        return
    }

    foreach ($row in @(Get-IcsRows)) {
        Write-Output ("ics seen: " + $row.Name + " share=" + $row.SharingEnabled + " type=" + $row.SharingType + " guid=" + $row.Guid)
    }

    foreach ($row in @(Get-IcsRows)) {
        # Keep the hotspot NIC as private if it already is — dropping it
        # races Mobile Hotspot's own ICS and often 0x80040201's the rebind.
        $keepPrivate = ($row.Guid -eq $prv.Guid -and $row.SharingEnabled -and $row.SharingType -eq 1)
        if ($row.SharingEnabled -and -not $keepPrivate) {
            try {
                $row.Cfg.DisableSharing()
                Write-Output ("ics: disabled sharing on " + $row.Name)
            } catch {
                Write-Output ("ics: disable skipped on " + $row.Name + " (" + $_.Exception.Message + ")")
            }
        }
    }
    Start-Sleep -Seconds 1

    $pub = Get-FreshIcsRow $publicAdapter
    $prv = Get-FreshIcsRow $privateAdapter
    try {
        if (-not $pub.SharingEnabled -or $pub.SharingType -ne 0) {
            $pub.Cfg.EnableSharing(0)
        }
    } catch {
        throw ("EnableSharing public on '" + $pub.Name + "': " + $_.Exception.Message)
    }
    try {
        if (-not $prv.SharingEnabled -or $prv.SharingType -ne 1) {
            $prv = Get-FreshIcsRow $privateAdapter
            $prv.Cfg.EnableSharing(1)
        }
    } catch {
        throw ("EnableSharing private on '" + $prv.Name + "': " + $_.Exception.Message)
    }

    $pub = Get-FreshIcsRow $publicAdapter
    $prv = Get-FreshIcsRow $privateAdapter
    if (-not ($pub.SharingEnabled -and $pub.SharingType -eq 0)) {
        throw "failed to set public sharing on $($publicAdapter.Name)"
    }
    if (-not ($prv.SharingEnabled -and $prv.SharingType -eq 1)) {
        throw "failed to set private sharing on $($privateAdapter.Name)"
    }
    Write-Output ("ics: public  (source) = " + $pub.Name + " [" + $publicAdapter.InterfaceDescription + "]")
    Write-Output ("ics: private (hotspot) = " + $prv.Name + " [" + $privateAdapter.InterfaceDescription + "]")
}

function Wait-HotspotAdapter([int]$seconds = 15) {
    $deadline = (Get-Date).AddSeconds($seconds)
    do {
        $h = Get-HotspotAdapter
        if ($h) { return $h }
        Start-Sleep -Milliseconds 400
    } while ((Get-Date) -lt $deadline)
    return $null
}

function Show-IcsState {
    Write-Output '--- ICS ---'
    foreach ($row in Get-IcsRows) {
        if (-not $row.SharingEnabled) { continue }
        $side = if ($row.SharingType -eq 0) { 'public/source' } else { 'private/hotspot' }
        Write-Output ("ics " + $side + ": " + $row.Name + " / " + $row.Device)
    }
    $tun = Get-TunAdapter
    if ($tun) {
        Write-Output ("tun: " + $tun.Name + " [" + $tun.InterfaceDescription + "] " + $tun.Status)
    } else {
        Write-Output 'tun: none'
    }
    $hot = Get-HotspotAdapter
    if ($hot) {
        Write-Output ("hotspot nic: " + $hot.Name + " [" + $hot.InterfaceDescription + "]")
    } else {
        Write-Output 'hotspot nic: none'
    }
}

function Set-HotspotNicLowPriority($adapter) {
    if (-not $adapter) { return }
    Set-NetIPInterface -InterfaceIndex $adapter.ifIndex -AddressFamily IPv4 -InterfaceMetric 9999
    try {
        Set-NetIPInterface -InterfaceIndex $adapter.ifIndex -AddressFamily IPv6 -InterfaceMetric 9999
    } catch {}
    Write-Output ("metric: " + $adapter.Name + " = 9999 (auto_detect should prefer WLAN)")
}

function Set-HotspotUpstream {
    $hot = Get-HotspotAdapter
    if (-not $hot) { throw "hotspot adapter not up (192.168.137.1 / Wi-Fi Direct)" }
    $tun = Get-TunAdapter
    $wlan = Get-WlanAdapter
    $icsError = $null
    try {
        if ($tun -and $tun.Status -eq 'Up') {
            Write-Output "upstream: TUN (guests follow v2rayN/sing-box routing)"
            Enable-IcsPair $tun $hot
        } elseif ($wlan) {
            Write-Output "upstream: WLAN (no TUN adapter)"
            Enable-IcsPair $wlan $hot
        } else {
            throw "no TUN or WLAN adapter to share"
        }
    } catch {
        $icsError = $_
        Write-Output ("ics: " + $_.Exception.Message)
        Write-Output "ics: WinRT Mobile Hotspot often owns sharing; classic ICS rebind is skipped"
    }
    Set-HotspotNicLowPriority $hot
    if ($icsError) { throw $icsError }
}
