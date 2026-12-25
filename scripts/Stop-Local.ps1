# Stops only matching processes recorded by this project's local launcher.
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$statePath = Join-Path $root '.local\runtime-state.json'
if (!(Test-Path -LiteralPath $statePath)) {
    Write-Host 'No local PayFlow runtime is recorded.'
    return
}
$state = Get-Content -LiteralPath $statePath -Raw | ConvertFrom-Json
if ($state.projectRoot -ne $root) { throw 'Runtime state belongs to a different project; refusing to stop processes.' }
$expectedData = Join-Path $root '.local\postgres\data'
if ($state.postgresData -ne $expectedData) { throw 'Unexpected PostgreSQL data directory in runtime state.' }
$launcher = Get-Process -Id $state.launcher.id -ErrorAction SilentlyContinue
if ($launcher -and $launcher.StartTime.ToUniversalTime().Ticks -eq ([DateTime]$state.launcher.startedUtc).ToUniversalTime().Ticks) {
    [IO.File]::WriteAllText((Join-Path $root '.local\stop.request'), $state.runId)
    for ($attempt = 0; $attempt -lt 60; $attempt++) {
        if (!(Test-Path -LiteralPath $statePath)) {
            Write-Host 'PayFlow stopped cleanly. PostgreSQL data and .env were preserved.'
            return
        }
        Start-Sleep -Seconds 1
    }
    throw 'The local launcher did not finish shutdown within 60 seconds; inspect .local\logs.'
}
$ordered = @($state.processes | Where-Object { $_.name -ne 'postgres' }) +
    @($state.processes | Where-Object { $_.name -eq 'postgres' })
foreach ($record in $ordered) {
    $process = Get-Process -Id $record.id -ErrorAction SilentlyContinue
    if (!$process) { continue }
    if ($process.StartTime.ToUniversalTime().Ticks -ne ([DateTime]$record.startedUtc).ToUniversalTime().Ticks) {
        Write-Warning "PID $($record.id) was reused; it will not be stopped."
        continue
    }
    $info = Get-CimInstance Win32_Process -Filter "ProcessId = $($process.Id)"
    if (!$info -and !(Get-Process -Id $record.id -ErrorAction SilentlyContinue)) { continue }
    if (!$info -or !$info.CommandLine -or $info.CommandLine.IndexOf($root, [StringComparison]::OrdinalIgnoreCase) -lt 0) {
        throw "PID $($process.Id) does not match the project's command path; refusing to stop it."
    }
    if ($record.name -eq 'postgres') {
        if ([IO.Path]::GetFileName($info.ExecutablePath) -ne 'postgres.exe') { throw 'Unexpected database executable.' }
        $control = Join-Path (Split-Path $info.ExecutablePath -Parent) 'pg_ctl.exe'
        & $control -D $expectedData -m fast -w -t 30 stop | Out-Null
        $process.Refresh()
        if ($LASTEXITCODE -ne 0 -and !$process.HasExited) { throw 'PostgreSQL did not stop cleanly.' }
    }
    else { Stop-Process -Id $process.Id }
}
Write-Host 'Stopped recorded local PayFlow processes. PostgreSQL data and .env were preserved.'
