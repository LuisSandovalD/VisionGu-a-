$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$version = '12.4.16'
$grafanaHome = Join-Path $root "grafana/data/runtime/grafana-$version"
$grafana = Join-Path $grafanaHome 'bin/grafana.exe'

$config = @{}
foreach ($line in Get-Content -LiteralPath (Join-Path $root '.env')) {
    if ($line -match '^([A-Z_0-9]+)=(.*)$') { $config[$Matches[1]] = $Matches[2] }
}
foreach ($key in @('GRAFANA_DB_HOST','GRAFANA_DB_PORT','GRAFANA_DB_NAME','GRAFANA_DB_USER','GRAFANA_DB_PASSWORD')) {
    if (!$config[$key]) { throw "Missing $key in .env" }
    Set-Item -Path "Env:$key" -Value $config[$key]
}
if (!$config.GRAFANA_ADMIN_PASSWORD) { throw 'Missing GRAFANA_ADMIN_PASSWORD in .env' }
$port = if ($config.GRAFANA_PORT) { $config.GRAFANA_PORT } else { '3000' }
$env:GF_SECURITY_ADMIN_USER = $config.GRAFANA_ADMIN_USER
$env:GF_SECURITY_ADMIN_PASSWORD = $config.GRAFANA_ADMIN_PASSWORD
$env:GF_USERS_ALLOW_SIGN_UP = 'false'
$env:GF_AUTH_ANONYMOUS_ENABLED = 'false'
$env:GF_SERVER_HTTP_ADDR = '127.0.0.1'
$env:GF_SERVER_HTTP_PORT = $port
$env:GF_SERVER_ROOT_URL = "http://localhost:$port"
$env:GF_ANALYTICS_REPORTING_ENABLED = 'false'
$env:GF_ANALYTICS_CHECK_FOR_UPDATES = 'false'
$env:GF_ANALYTICS_CHECK_FOR_PLUGIN_UPDATES = 'false'
$env:GF_PLUGINS_PREINSTALL_DISABLED = 'true'
$env:GF_DATABASE_WAL = 'true'
$env:GF_PATHS_PROVISIONING = Join-Path $root 'grafana/provisioning'
$env:GF_PATHS_DATA = Join-Path $env:LOCALAPPDATA 'VisionGuia\Grafana-12.4.16\data'
$env:GF_PATHS_LOGS = Join-Path $env:GF_PATHS_DATA 'logs'
$env:VISIONGUIA_DASHBOARD_PATH = Join-Path $root 'grafana/dashboards'
try {
    $health = Invoke-RestMethod "http://127.0.0.1:$port/api/health" -TimeoutSec 2
} catch {}
if ($health -and $health.version -ne $version) { throw "Port $port is in use by Grafana $($health.version)." }
if ($health.database -eq 'ok') {
    Write-Output "Grafana $($health.version) is ready at http://localhost:$port"
    return
}
if (!(Test-Path (Join-Path $grafanaHome '.visionguia-install-complete'))) {
    py -3.13 (Join-Path $PSScriptRoot 'install_grafana_windows.py')
    if ($LASTEXITCODE -ne 0) { throw 'Grafana installation failed' }
}
New-Item -ItemType Directory -Force $env:GF_PATHS_DATA | Out-Null
$process = Start-Process -FilePath $grafana -ArgumentList 'server' -WorkingDirectory $grafanaHome -WindowStyle Hidden -PassThru `
    -RedirectStandardOutput (Join-Path $env:GF_PATHS_DATA 'stdout.log') `
    -RedirectStandardError (Join-Path $env:GF_PATHS_DATA 'stderr.log')
$deadline = (Get-Date).AddMinutes(4)
do {
    if ($process.HasExited) { throw 'Grafana stopped during startup. Check grafana/data/windows-12/stdout.log.' }
    try {
        $health = Invoke-RestMethod "http://127.0.0.1:$port/api/health" -TimeoutSec 2
        if ($health.database -eq 'ok') {
            Write-Output "Grafana $($health.version) running at http://localhost:$port (PID $($process.Id))"
            return
        }
    } catch { Start-Sleep -Seconds 1 }
} while ((Get-Date) -lt $deadline)
throw 'Grafana did not become ready. Check grafana/data/windows-12/stdout.log.'
