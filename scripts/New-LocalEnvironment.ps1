# Generates local-only secrets without overwriting an existing environment.
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$path = Join-Path (Split-Path $PSScriptRoot -Parent) '.env'
if (Test-Path -LiteralPath $path) { throw '.env already exists; it was not changed.' }
function New-RandomValue([int]$Length = 32) {
    $bytes = New-Object byte[] $Length
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    return [Convert]::ToBase64String($bytes)
}
$lines = @(
    'POSTGRES_USER=payflow'
    "POSTGRES_PASSWORD=$(New-RandomValue)"
    "JWT_SECRET=$(New-RandomValue)"
    "INTERNAL_API_KEY=$(New-RandomValue)"
    'ADMIN_EMAIL=admin@payflow.example'
    "ADMIN_PASSWORD=$(New-RandomValue)"
    "DEMO_CUSTOMER_PASSWORD=$(New-RandomValue)"
)
$stream = [System.IO.File]::Open($path, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
try {
    $bytes = [System.Text.UTF8Encoding]::new($false).GetBytes(($lines -join "`n") + "`n")
    $stream.Write($bytes, 0, $bytes.Length)
} finally { $stream.Dispose() }
Write-Host 'Created .env with random local-only values. Keep it private; do not commit it.'
