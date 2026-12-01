$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$backend = Join-Path $root 'backend'
$python = Join-Path $backend '.venv/Scripts/python.exe'
$logDir = Join-Path $root 'grafana/data/backend'
$portEntry = Get-Content (Join-Path $root '.env') | Where-Object { $_ -match '^BACKEND_PORT=\d+$' }
$port = if ($portEntry) { $portEntry.Split('=')[1] } else { '8000' }
$url = "http://127.0.0.1:$port/health"
try {
    $health = Invoke-RestMethod $url -TimeoutSec 2
    if ($health.database -eq 'ok') { Write-Output "VisionGuia API is ready at $url"; return }
} catch {}
New-Item -ItemType Directory -Force $logDir | Out-Null
$process = Start-Process -FilePath $python -ArgumentList @(
    '-m', 'uvicorn', 'app.main:app', '--host', '127.0.0.1', '--port', $port
) -WorkingDirectory $backend -WindowStyle Hidden -PassThru `
    -RedirectStandardOutput (Join-Path $logDir 'stdout.log') `
    -RedirectStandardError (Join-Path $logDir 'stderr.log')
for ($attempt = 0; $attempt -lt 20; $attempt++) {
    if ($process.HasExited) { throw 'FastAPI stopped. Check grafana/data/backend/stderr.log.' }
    try {
        $health = Invoke-RestMethod $url -TimeoutSec 2
        if ($health.database -eq 'ok') { Write-Output "VisionGuia API is ready at $url (PID $($process.Id))"; return }
    } catch { Start-Sleep -Seconds 1 }
}
throw 'FastAPI did not become ready. Check grafana/data/backend/stderr.log.'
