# Bootstraps a build environment for Stoa on a bare Windows machine:
# JDK 17 (Temurin), Gradle, and the Android SDK (platform 35 + build-tools).
# Nothing is installed system-wide; everything lands in -ToolsDir.
# Writes local.properties (sdk.dir) into the repo root.
#
# Usage:  powershell -ExecutionPolicy Bypass -File scripts\setup-windows-build-env.ps1 [-ToolsDir C:\some\dir]
# After it finishes, build with:
#   $env:JAVA_HOME = "<ToolsDir>\jdk17"
#   .\gradlew.bat :app:assembleDebug

[CmdletBinding()]
param(
    [string]$ToolsDir = (Join-Path $env:USERPROFILE ".stoa-tools"),
    [string]$RepoRoot = "",
    [string]$GradleVersion = "8.14.2"
)

$ErrorActionPreference = 'Stop'

# $PSScriptRoot is not reliable in param defaults under Windows PowerShell 5.1.
if (-not $RepoRoot) {
    $scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
    $RepoRoot = Split-Path -Parent $scriptDir
}
$ProgressPreference = 'SilentlyContinue'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

New-Item -ItemType Directory -Force -Path $ToolsDir | Out-Null

# --- JDK 17 (Temurin latest GA) ---------------------------------------------
$JdkHome = Join-Path $ToolsDir 'jdk17'
if (!(Test-Path $JdkHome)) {
    Write-Host "Downloading JDK 17..."
    $zip = Join-Path $ToolsDir 'jdk17.zip'
    Invoke-WebRequest -UseBasicParsing -OutFile $zip -Uri `
        'https://api.adoptium.net/v3/binary/latest/17/ga/windows/x64/jdk/hotspot/normal/eclipse?project=jdk'
    $tmp = Join-Path $ToolsDir 'jdk17-tmp'
    Expand-Archive $zip -DestinationPath $tmp -Force
    $inner = Get-ChildItem $tmp -Directory | Select-Object -First 1
    Move-Item $inner.FullName $JdkHome
    Remove-Item $zip -Force
    Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue
}
Write-Host "JDK OK: $JdkHome"

# --- Gradle ------------------------------------------------------------------
$GradleHome = Join-Path $ToolsDir "gradle-$GradleVersion"
if (!(Test-Path $GradleHome)) {
    Write-Host "Downloading Gradle $GradleVersion..."
    $zip = Join-Path $ToolsDir 'gradle.zip'
    Invoke-WebRequest -UseBasicParsing -OutFile $zip -Uri `
        "https://services.gradle.org/distributions/gradle-$GradleVersion-bin.zip"
    Expand-Archive $zip -DestinationPath $ToolsDir -Force
    Remove-Item $zip -Force
}
Write-Host "GRADLE OK: $GradleHome"

# --- Android SDK command-line tools -----------------------------------------
$Sdk = Join-Path $ToolsDir 'android-sdk'
$SdkManager = Join-Path $Sdk 'cmdline-tools\latest\bin\sdkmanager.bat'
if (!(Test-Path $SdkManager)) {
    Write-Host "Downloading Android command-line tools..."
    $zip = Join-Path $ToolsDir 'clt.zip'
    Invoke-WebRequest -UseBasicParsing -OutFile $zip -Uri `
        'https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip'
    $tmp = Join-Path $ToolsDir 'clt-tmp'
    Expand-Archive $zip -DestinationPath $tmp -Force
    New-Item -ItemType Directory -Force -Path (Join-Path $Sdk 'cmdline-tools') | Out-Null
    Move-Item (Join-Path $tmp 'cmdline-tools') (Join-Path $Sdk 'cmdline-tools\latest')
    Remove-Item $zip -Force
    Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue
}
Write-Host "CLT OK"

# --- SDK packages -------------------------------------------------------------
$env:JAVA_HOME = $JdkHome
$env:Path = "$JdkHome\bin;$env:Path"
Write-Host "Accepting SDK licenses..."
1..15 | ForEach-Object { 'y' } | & $SdkManager --sdk_root=$Sdk --licenses *> (Join-Path $ToolsDir 'sdk-licenses.log')
Write-Host "Installing SDK packages (platform-tools, android-35, build-tools 35.0.0)..."
& $SdkManager --sdk_root=$Sdk 'platform-tools' 'platforms;android-35' 'build-tools;35.0.0' | Out-Null
Write-Host "SDK OK: $Sdk"

# --- local.properties ----------------------------------------------------------
$sdkForwardSlash = $Sdk -replace '\\', '/'
Set-Content -Path (Join-Path $RepoRoot 'local.properties') -Value "sdk.dir=$sdkForwardSlash"
Write-Host "local.properties written"
Write-Host "ALL DONE"
