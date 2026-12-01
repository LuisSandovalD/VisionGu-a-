param([string]$Serial)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$adb = Get-Command adb.exe -ErrorAction SilentlyContinue
if ($adb) {
    $adbPath = $adb.Source
} elseif ($env:ANDROID_HOME -and (Test-Path (Join-Path $env:ANDROID_HOME 'platform-tools/adb.exe'))) {
    $adbPath = Join-Path $env:ANDROID_HOME 'platform-tools/adb.exe'
} else {
    $adbPath = Join-Path $env:LOCALAPPDATA 'Android/Sdk/platform-tools/adb.exe'
}
if (!(Test-Path -LiteralPath $adbPath)) { throw 'Install Android SDK Platform-Tools or add adb to PATH.' }

& (Join-Path $PSScriptRoot 'start_backend_windows.ps1')
$portEntry = Get-Content (Join-Path $root '.env') | Where-Object { $_ -match '^BACKEND_PORT=\d+$' }
$hostPort = if ($portEntry) { $portEntry.Split('=')[1] } else { '8000' }
$deviceArgs = if ($Serial) { @('-s', $Serial) } else { @() }
& $adbPath @deviceArgs reverse tcp:8000 "tcp:$hostPort"
if ($LASTEXITCODE -ne 0) { throw 'Connect an Android device and authorize USB debugging.' }
Write-Output 'USB forwarding ready. Debug URL: http://127.0.0.1:8000'
