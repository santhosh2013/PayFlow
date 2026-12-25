# Runs the real PostgreSQL-backed core on loopback without Docker, Kafka, or Redis.
[CmdletBinding()]
param(
    [string]$PostgresBin = 'C:\Program Files\PostgreSQL\17\bin',
    [switch]$SkipBuild,
    [switch]$NoSeed
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$local = Join-Path $root '.local'
$data = Join-Path $local 'postgres\data'
$logs = Join-Path $local 'logs'
$runtime = Join-Path $local 'runtime'
$statePath = Join-Path $local 'runtime-state.json'
$stopPath = Join-Path $local 'stop.request'
$runId = [Guid]::NewGuid().ToString()
$services = @(
    @{ name = 'auth'; port = 8081 },
    @{ name = 'account'; port = 8082 },
    @{ name = 'transfer'; port = 8083 },
    @{ name = 'ledger'; port = 8084 },
    @{ name = 'reconciliation'; port = 8086 }
)
$children = [System.Collections.Generic.List[object]]::new()
$records = [System.Collections.Generic.List[object]]::new()
$postgres = $null
$lock = $null

function Assert-FreePort([int]$Port) {
    $listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, $Port)
    try { $listener.Start() }
    catch [System.Net.Sockets.SocketException] {
        throw "Port $Port is already occupied. Stop the conflicting application; this launcher will not terminate it."
    }
    finally { $listener.Stop() }
}

function Save-State {
    $state = @{
        projectRoot = $root
        postgresData = $data
        runId = $runId
        launcher = @{ id = $PID; startedUtc = (Get-Process -Id $PID).StartTime.ToUniversalTime().ToString('o') }
        processes = @($records.ToArray())
    }
    [System.IO.File]::WriteAllText($statePath, ($state | ConvertTo-Json -Depth 5))
}

function Start-OwnedProcess([string]$Name, [string]$Executable, [string[]]$Arguments) {
    $process = Start-Process -FilePath $Executable -ArgumentList $Arguments -WorkingDirectory $root `
        -RedirectStandardOutput (Join-Path $logs "$Name.out.log") `
        -RedirectStandardError (Join-Path $logs "$Name.err.log") -NoNewWindow -PassThru
    $children.Add($process)
    $records.Add(@{ name = $Name; id = $process.Id; startedUtc = $process.StartTime.ToUniversalTime().ToString('o') })
    Save-State
    return $process
}

function Wait-Http([string]$Name, [string]$Url, [System.Diagnostics.Process]$Process) {
    $deadline = [DateTime]::UtcNow.AddSeconds(180)
    while ([DateTime]::UtcNow -lt $deadline) {
        $Process.Refresh()
        if ($Process.HasExited) { throw "$Name exited. Inspect .local\logs\$Name.err.log and $Name.out.log." }
        try {
            $response = Invoke-WebRequest -UseBasicParsing -Uri $Url -TimeoutSec 3
            if ($response.StatusCode -eq 200) { Write-Host "$Name ready."; return }
        }
        catch [System.Net.WebException] {
            if ($_.Exception.Response -and [int]$_.Exception.Response.StatusCode -notin @(502, 503, 504)) { throw }
        }
        Start-Sleep -Milliseconds 500
    }
    throw "$Name did not become ready within 180 seconds. Inspect .local\logs."
}

try {
    foreach ($binary in @('postgres.exe', 'initdb.exe', 'pg_ctl.exe', 'pg_isready.exe', 'psql.exe')) {
        if (!(Test-Path -LiteralPath (Join-Path $PostgresBin $binary))) {
            throw "PostgreSQL 17 binary missing: $binary. Supply -PostgresBin with its installation directory."
        }
    }
    $java = (Get-Command java.exe -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
    $node = (Get-Command node.exe -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
    $vite = Join-Path $root 'frontend\node_modules\vite\bin\vite.js'
    if (!(Test-Path -LiteralPath $vite)) { throw 'Frontend packages are missing. Run npm --prefix frontend ci, then retry.' }
    foreach ($port in @(3000, 8081, 8082, 8083, 8084, 8086, 55432)) { Assert-FreePort $port }
    New-Item -ItemType Directory -Path $logs, $runtime, (Split-Path $data -Parent) -Force | Out-Null
    try { $lock = [System.IO.File]::Open((Join-Path $local 'launcher.lock'), 'OpenOrCreate', 'ReadWrite', 'None') }
    catch [System.IO.IOException] { throw 'A local PayFlow launcher is already running.' }
    if (Test-Path -LiteralPath $stopPath) { Remove-Item -LiteralPath $stopPath }
    if (!(Test-Path -LiteralPath (Join-Path $root '.env'))) { & (Join-Path $PSScriptRoot 'New-LocalEnvironment.ps1') }

    $configuration = @{}
    foreach ($line in [System.IO.File]::ReadAllLines((Join-Path $root '.env'))) {
        if ([string]::IsNullOrWhiteSpace($line) -or $line.TrimStart().StartsWith('#')) { continue }
        if ($line -notmatch '^([A-Z][A-Z0-9_]*)=(.*)$') { throw 'Invalid .env syntax; expected NAME=value lines.' }
        $configuration[$Matches[1]] = $Matches[2]
    }
    $required = @('POSTGRES_USER', 'POSTGRES_PASSWORD', 'JWT_SECRET', 'INTERNAL_API_KEY',
        'ADMIN_EMAIL', 'ADMIN_PASSWORD', 'DEMO_CUSTOMER_PASSWORD')
    foreach ($key in $required) {
        if ([string]::IsNullOrWhiteSpace($configuration[$key])) { throw "Missing required .env setting: $key" }
        [Environment]::SetEnvironmentVariable($key, $configuration[$key], 'Process')
    }
    if ($env:POSTGRES_USER -notmatch '^[a-z_][a-z0-9_]{0,62}$') { throw 'POSTGRES_USER must be a simple lowercase PostgreSQL identifier.' }
    if ([Convert]::FromBase64String($env:JWT_SECRET).Length -lt 32) { throw 'JWT_SECRET requires at least 32 decoded bytes.' }
    if ($env:INTERNAL_API_KEY.Length -lt 32) { throw 'INTERNAL_API_KEY requires at least 32 characters.' }

    if (!$SkipBuild) {
        Push-Location $root
        try {
            & (Join-Path $root 'gradlew.bat') --no-daemon :auth-service:bootJar :account-service:bootJar `
                :transfer-service:bootJar :ledger-service:bootJar :reconciliation-service:bootJar
            if ($LASTEXITCODE -ne 0) { throw 'Backend build failed; no application processes were started.' }
        }
        finally { Pop-Location }
    }
    foreach ($service in $services) {
        $jar = Join-Path $root "$($service.name)-service\build\libs\app.jar"
        if (!(Test-Path -LiteralPath $jar)) { throw "Missing executable JAR for $($service.name). Run without -SkipBuild." }
        Copy-Item -LiteralPath $jar -Destination (Join-Path $runtime "$($service.name)-service.jar") -Force
    }

    if (!(Test-Path -LiteralPath (Join-Path $data 'PG_VERSION'))) {
        $passwordFile = Join-Path $local 'postgres\init-password.tmp'
        [System.IO.File]::WriteAllText($passwordFile, $env:POSTGRES_PASSWORD)
        try {
            & (Join-Path $PostgresBin 'initdb.exe') -D $data -U $env:POSTGRES_USER --auth=scram-sha-256 `
                "--pwfile=$passwordFile" --encoding=UTF8 --locale=C *> (Join-Path $logs 'postgres-init.log')
            if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL initialization failed; inspect .local\logs\postgres-init.log. No existing database was changed.' }
        }
        finally { Remove-Item -LiteralPath $passwordFile -ErrorAction Stop }
    }
    $postgres = Start-OwnedProcess 'postgres' (Join-Path $PostgresBin 'postgres.exe') @('-D', "`"$data`"", '-p', '55432', '-h', '127.0.0.1')
    $dbReady = $false
    for ($attempt = 0; $attempt -lt 60; $attempt++) {
        & (Join-Path $PostgresBin 'pg_isready.exe') -h 127.0.0.1 -p 55432 -U $env:POSTGRES_USER -d postgres *> $null
        if ($LASTEXITCODE -eq 0) { $dbReady = $true; break }
        $postgres.Refresh()
        if ($postgres.HasExited) { throw 'Local PostgreSQL exited; inspect .local\logs\postgres.err.log.' }
        Start-Sleep -Milliseconds 500
    }
    if (!$dbReady) { throw 'Local PostgreSQL did not become ready.' }
    $env:PGPASSWORD = $env:POSTGRES_PASSWORD
    foreach ($service in $services) {
        $database = "payflow_$($service.name)"
        $exists = & (Join-Path $PostgresBin 'psql.exe') -h 127.0.0.1 -p 55432 -U $env:POSTGRES_USER `
            -d postgres -v ON_ERROR_STOP=1 -tAc "SELECT 1 FROM pg_database WHERE datname='$database'"
        if ($LASTEXITCODE -ne 0) { throw 'Cannot authenticate to the local database. Preserve the .env used when this cluster was initialized.' }
        if ("$exists".Trim() -ne '1') {
            & (Join-Path $PostgresBin 'psql.exe') -h 127.0.0.1 -p 55432 -U $env:POSTGRES_USER `
                -d postgres -v ON_ERROR_STOP=1 -c "CREATE DATABASE $database" | Out-Null
            if ($LASTEXITCODE -ne 0) { throw "Could not create local database $database." }
        }
    }

    foreach ($key in @('SPRING_CONFIG_LOCATION', 'SPRING_CONFIG_ADDITIONAL_LOCATION', 'SPRING_APPLICATION_JSON',
        'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS')) { [Environment]::SetEnvironmentVariable($key, $null, 'Process') }
    $env:SPRING_PROFILES_ACTIVE = 'local-demo'
    $env:DB_USER = $env:POSTGRES_USER
    $env:DB_PASSWORD = $env:POSTGRES_PASSWORD
    $env:SPRING_DATASOURCE_USERNAME = $env:POSTGRES_USER
    $env:SPRING_DATASOURCE_PASSWORD = $env:POSTGRES_PASSWORD
    $env:CORS_ALLOWED_ORIGINS = 'http://localhost:3000,http://127.0.0.1:3000'
    foreach ($service in $services) {
        [Environment]::SetEnvironmentVariable(($service.name.ToUpperInvariant() + '_SERVICE_URL'), "http://127.0.0.1:$($service.port)", 'Process')
    }
    $startedServices = @{}
    foreach ($service in $services) {
        $env:PORT = "$($service.port)"
        $env:DB_URL = "jdbc:postgresql://127.0.0.1:55432/payflow_$($service.name)"
        $env:SPRING_DATASOURCE_URL = $env:DB_URL
        $jar = Join-Path $runtime "$($service.name)-service.jar"
        $arguments = @('-Xms64m', '-Xmx256m', '-jar', "`"$jar`"", '--server.address=127.0.0.1')
        if ($service.name -eq 'transfer') { $arguments += '--payflow.outbox.enabled=false' }
        $startedServices[$service.name] = Start-OwnedProcess $service.name $java $arguments
    }
    foreach ($service in $services) {
        Wait-Http $service.name "http://127.0.0.1:$($service.port)/actuator/health/readiness" $startedServices[$service.name]
    }
    $frontend = Start-OwnedProcess 'frontend' $node @("`"$vite`"", "`"$(Join-Path $root 'frontend')`"",
        '--mode', 'local-demo', '--host', '127.0.0.1', '--port', '3000', '--strictPort')
    Wait-Http 'frontend' 'http://127.0.0.1:3000' $frontend
    if (!$NoSeed) {
        $env:PAYFLOW_BASE_URL = 'http://127.0.0.1:3000'
        & $node (Join-Path $PSScriptRoot 'seed-demo.mjs')
        if ($LASTEXITCODE -ne 0) { throw 'Demo seeding failed; the launcher will stop its own processes.' }
    }
    Write-Host ''
    Write-Host 'PayFlow is running at http://localhost:3000'
    Write-Host 'Login: sender@payflow.example. Use DEMO_CUSTOMER_PASSWORD from your private .env.'
    Write-Host 'Kafka delivery and Redis gateway/rate limiting are NOT running in this local demo.'
    Write-Host 'Database files persist in .local\postgres. Do not delete them to stop the application.'
    Write-Host 'Keep this terminal open. Press Ctrl+C to stop, or run scripts\Stop-Local.ps1 in another terminal.'
    while ($true) {
        if ((Test-Path -LiteralPath $stopPath) -and [IO.File]::ReadAllText($stopPath) -eq $runId) { break }
        foreach ($process in $children) {
            $process.Refresh()
            if ($process.HasExited) { throw "A local process exited (PID $($process.Id)). Inspect .local\logs." }
        }
        Start-Sleep -Seconds 2
    }
}
finally {
    foreach ($process in $children) {
        if ($postgres -and $process.Id -eq $postgres.Id) { continue }
        $process.Refresh()
        if (!$process.HasExited) { Stop-Process -Id $process.Id -ErrorAction Continue }
    }
    if ($postgres) {
        $postgres.Refresh()
        if (!$postgres.HasExited) {
            & (Join-Path $PostgresBin 'pg_ctl.exe') -D $data -m fast -w -t 30 stop | Out-Null
            if ($LASTEXITCODE -ne 0) { Write-Warning 'Local PostgreSQL did not confirm shutdown; inspect its log before restarting.' }
        }
    }
    if ($lock) {
        if (Test-Path -LiteralPath $statePath) { Remove-Item -LiteralPath $statePath }
        if (Test-Path -LiteralPath $stopPath) { Remove-Item -LiteralPath $stopPath }
        $lock.Dispose()
    }
}
