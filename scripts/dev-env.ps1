# Usage: . .\scripts\dev-env.ps1
if (-not (Test-Path .env)) { throw 'Copy .env.example to .env and fill in local values first.' }
Get-Content .env | Where-Object { $_ -match '^\s*[A-Z0-9_]+=' } | ForEach-Object {
    $k, $v = $_ -split '=', 2
    [Environment]::SetEnvironmentVariable($k.Trim(), $v.Trim(), 'Process')
}
Write-Host 'PayShield env loaded (values not printed).'
