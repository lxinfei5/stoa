# Keep `adb forward tcp:1080 tcp:1080` while a USB/debug phone is online.
# Installed as a user logon task by install-adb-forward-watch.ps1.
[CmdletBinding()]
param(
    [int]$Port = 1080
)
$ErrorActionPreference = 'Continue'

$mutex = New-Object System.Threading.Mutex($false, 'Local\StoaAdbForwardWatch')
if (-not $mutex.WaitOne(0)) { exit 0 }

$logDir = Join-Path $env:LOCALAPPDATA 'stoa'
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
$logFile = Join-Path $logDir 'adb-forward-watch.log'

function Write-Log([string]$msg) {
    $line = '{0} {1}' -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $msg
    Add-Content -Path $logFile -Value $line -Encoding UTF8
}

function Find-Adb {
    foreach ($root in @(
        $env:ANDROID_HOME,
        $env:ANDROID_SDK_ROOT
    )) {
        if ($root) {
            $c = Join-Path $root 'platform-tools\adb.exe'
            if (Test-Path $c) { return $c }
        }
    }
    $repo = Split-Path -Parent $PSScriptRoot
    $props = Join-Path $repo 'local.properties'
    if (Test-Path $props) {
        $sdk = (Select-String -Path $props -Pattern '^\s*sdk\.dir=(.+)$' | Select-Object -First 1)
        if ($sdk) {
            $c = Join-Path ($sdk.Matches[0].Groups[1].Value.Trim() -replace '\\', '/') 'platform-tools/adb.exe'
            $c = [IO.Path]::GetFullPath($c)
            if (Test-Path $c) { return $c }
        }
    }
    $c = 'C:\Agent\tools\android-sdk\platform-tools\adb.exe'
    if (Test-Path $c) { return $c }
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    return $null
}

function Get-OnlineSerials([string]$adb) {
    & $adb devices 2>$null | ForEach-Object {
        if ($_ -match '^(\S+)\s+device$') { $Matches[1] }
    }
}

function Ensure-Forward([string]$adb, [int]$port) {
    $serials = @(Get-OnlineSerials $adb)
    if ($serials.Count -eq 0) { return $false }
    $serial = $serials[0]
    & $adb -s $serial forward --remove ("tcp:{0}" -f $port) 2>$null | Out-Null
    $out = & $adb -s $serial forward ("tcp:{0}" -f $port) ("tcp:{0}" -f $port) 2>&1 | Out-String
    $list = & $adb forward --list 2>$null | Out-String
    if ($list -match [regex]::Escape("tcp:$port")) {
        Write-Log ("forward ok serial=$serial tcp:$port")
        return $true
    }
    Write-Log ("forward failed serial=$serial $out")
    return $false
}

$adb = Find-Adb
if (-not $adb) {
    Write-Log 'adb.exe not found; exiting'
    exit 1
}
Write-Log "watch start adb=$adb port=$Port"

try {
    while ($true) {
        & $adb wait-for-device 2>$null | Out-Null
        Ensure-Forward $adb $Port | Out-Null
        while ($true) {
            $serials = @(Get-OnlineSerials $adb)
            if ($serials.Count -eq 0) { break }
            $list = & $adb forward --list 2>$null | Out-String
            if ($list -notmatch [regex]::Escape("tcp:$Port")) {
                Ensure-Forward $adb $Port | Out-Null
            }
            Start-Sleep -Seconds 3
        }
        Write-Log 'device gone; waiting'
    }
} finally {
    $mutex.ReleaseMutex() | Out-Null
}
