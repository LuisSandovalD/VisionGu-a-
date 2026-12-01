$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

if (!(Test-Path .env.local) -and !(Test-Path .env)) {
    neon env pull --project-id gentle-pine-09073597 --branch main --no-analytics
    if ($LASTEXITCODE -ne 0) { throw 'Neon env pull failed' }
}
python scripts\configure_env.py
if ($LASTEXITCODE -ne 0) { throw 'Environment setup failed' }

if (!(Test-Path backend\.venv)) {
    py -3.11 -m venv backend\.venv
    if ($LASTEXITCODE -ne 0) { throw 'Virtual environment setup failed' }
}
backend\.venv\Scripts\python.exe -m pip install -r backend\requirements-dev.txt
if ($LASTEXITCODE -ne 0) { throw 'Backend dependency installation failed' }

Push-Location backend
try {
    .\.venv\Scripts\python.exe -m alembic upgrade head
    if ($LASTEXITCODE -ne 0) { throw 'Alembic upgrade failed' }
    .\.venv\Scripts\python.exe -m scripts.provision_grafana_role
    if ($LASTEXITCODE -ne 0) { throw 'Grafana database role setup failed' }
    .\.venv\Scripts\python.exe -m pytest -q
    if ($LASTEXITCODE -ne 0) { throw 'Backend tests failed' }
} finally {
    Pop-Location
}

& "$PSScriptRoot\start_backend_windows.ps1"
& "$PSScriptRoot\start_grafana_windows.ps1"

