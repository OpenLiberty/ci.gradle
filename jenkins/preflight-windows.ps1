# Pre-flight check for the shared Windows agents, run before the ci.gradle build (see buildPipeline.groovy).
#
# The ci.gradle tests start Liberty servers on the ports of their test group (see groupPorts in buildPipeline.groovy), and
# the agents are long-lived and shared, so a server left behind by an earlier run makes later tests fail with port clashes
# (CWWKO0221E) or 404s. The pipeline runs this once per agent, before the test groups start, with the ports of all groups.
#
# 1. Stops Liberty servers left behind by an earlier ci.gradle run. Only processes whose command line points into a
#    Liberty install under a build\testBuilds directory (...\build\testBuilds\...\bin\tools\...) are touched, so the
#    Jenkins agent and other jobs' Java processes are never stopped.
# 2. Fails fast if one of the ports the tests use is still in use, so a port clash shows up here and not deep inside a test.

# -Ports is a comma separated list (a plain string, so it survives powershell -File from cmd).
param(
    [string]$Ports = '9080,9443,7777'
)

$ErrorActionPreference = 'Stop'

# Not named $ports: PowerShell variable names are case-insensitive, so that would be the [string] $Ports parameter.
$portList = @($Ports -split ',' | Where-Object { $_.Trim() } | ForEach-Object { [int]$_.Trim() })

$stray = Get-CimInstance Win32_Process | Where-Object {
    $_.CommandLine -and
    $_.CommandLine -like '*\build\testBuilds\*' -and
    $_.CommandLine -like '*\bin\tools\*'
}

foreach ($process in $stray) {
    Write-Host "Stopping stray Liberty process $($process.ProcessId): $($process.CommandLine)"
    Stop-Process -Id $process.ProcessId -Force -ErrorAction SilentlyContinue
}

if ($stray) {
    Start-Sleep -Seconds 5
}

$busy = @(Get-NetTCPConnection -State Listen -LocalPort $portList -ErrorAction SilentlyContinue)

if ($busy.Count -gt 0) {
    foreach ($connection in $busy) {
        $owner = Get-Process -Id $connection.OwningProcess -ErrorAction SilentlyContinue
        Write-Host "Port $($connection.LocalPort) is in use by PID $($connection.OwningProcess) ($($owner.ProcessName))"
    }
    Write-Host 'ERROR: required test ports are not free on this agent.'
    exit 1
}

Write-Host "Ports $($portList -join ', ') are free."
