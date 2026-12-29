# Run in a normal PowerShell terminal from the reviewed repository.
$ErrorActionPreference = 'Stop'
Set-Location (Resolve-Path (Join-Path $PSScriptRoot '..\..'))
$python = Join-Path (Get-Location) '.venv-sms-read\Scripts\python.exe'
if (!(Test-Path $python)) {
    if (Get-Command py -ErrorAction SilentlyContinue) {
        & py -3 -c "import sys; assert sys.version_info >= (3,11), 'Python 3.11+ required'"
        if ($LASTEXITCODE -ne 0) { throw 'Python 3.11+ required' }
        & py -3 -m venv .venv-sms-read
    } else {
        & python -c "import sys; assert sys.version_info >= (3,11), 'Python 3.11+ required'"
        if ($LASTEXITCODE -ne 0) { throw 'Python 3.11+ required' }
        & python -m venv .venv-sms-read
    }
    if ($LASTEXITCODE -ne 0) { throw 'Virtual environment creation failed' }
}
& $python -m pip install --disable-pip-version-check -r server/requirements.txt
if ($LASTEXITCODE -ne 0) { throw 'Dependency installation failed' }
& $python -m server.instance_setup init
if ($LASTEXITCODE -ne 0) { throw 'Setup stopped; check the message above before retrying' }
