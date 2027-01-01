# Records what runs on a shared Windows agent while the ci.gradle tests run (see buildPipeline.groovy).
#
# One line per sample in -LogFile: time, free/total memory, CPU, free disk space, Java / Liberty / Gradle daemon process counts and
# the PIDs listening on the test ports. Every 10th sample also lists the Java processes. The log is archived with the
# build, so that after a failure like "server.bat start ... RC= 22" it shows what was running on the machine at the time.
# The Jenkins agent process is left out and "-secret <value>" is masked, so no secret ends up in the archived log.
#
# Stops when -StopFile exists (written by the pipeline when the tests are done) or after -MaxMinutes.

param(
    [Parameter(Mandatory = $true)][string]$LogFile,
    [Parameter(Mandatory = $true)][string]$StopFile,
    [int]$IntervalSeconds = 60,
    [int]$MaxMinutes = 420,
    [string]$Ports = '9080,9443,7777'
)

# A monitoring problem must never fail the build.
$ErrorActionPreference = 'Continue'

$portList = @($Ports -split ',' | Where-Object { $_.Trim() } | ForEach-Object { [int]$_.Trim() })
$deadline = (Get-Date).AddMinutes($MaxMinutes)
$sample = 0

function Mask([string]$text) {
    if (-not $text) { return '' }
    return ($text -replace '-secret\s+\S+', '-secret ***')
}

while (-not (Test-Path -LiteralPath $StopFile) -and (Get-Date) -lt $deadline) {
    try {
        $os = Get-CimInstance Win32_OperatingSystem
        $cpu = (Get-CimInstance Win32_Processor | Measure-Object -Property LoadPercentage -Average).Average
        $processes = @(Get-CimInstance Win32_Process | Where-Object {
            $_.CommandLine -and $_.CommandLine -notlike '*agent.jar*' -and $_.CommandLine -notlike '*-secret*'
        })
        $java = @($processes | Where-Object { $_.Name -like 'java*' })
        $liberty = @($java | Where-Object { $_.CommandLine -like '*ws-launch.jar*' -or $_.CommandLine -like '*\bin\tools\*' })
        $daemons = @($java | Where-Object { $_.CommandLine -like '*GradleDaemon*' })
        $javaMb = [math]::Round((($java | Measure-Object -Property WorkingSetSize -Sum).Sum) / 1MB)
        # Free space of the drive of the workspace: each test group leaves about 15 GB of test output.
        $diskFreeGb = '?'
        try {
            $drive = (Get-Location).Drive.Name + ':'
            $diskFreeGb = [math]::Round((Get-CimInstance Win32_LogicalDisk -Filter "DeviceID='$drive'").FreeSpace / 1GB)
        } catch { }
        $listening = @(Get-NetTCPConnection -State Listen -LocalPort $portList -ErrorAction SilentlyContinue |
            ForEach-Object { "$($_.LocalPort)=PID$($_.OwningProcess)" })

        Add-Content -LiteralPath $LogFile -Value ('{0:yyyy-MM-dd HH:mm:ss} mem_free={1}MB/{2}MB cpu={3}% disk_free={9}GB java={4} ({5}MB) liberty={6} gradle_daemons={7} listening=[{8}]' -f
            (Get-Date), [math]::Round($os.FreePhysicalMemory / 1KB), [math]::Round($os.TotalVisibleMemorySize / 1KB),
            $cpu, $java.Count, $javaMb, $liberty.Count, $daemons.Count, ($listening -join ' '), $diskFreeGb)

        if ($sample % 10 -eq 0) {
            foreach ($p in $java) {
                $line = Mask $p.CommandLine
                if ($line.Length -gt 300) { $line = $line.Substring(0, 300) + '...' }
                Add-Content -LiteralPath $LogFile -Value ("    java PID $($p.ProcessId) $([math]::Round($p.WorkingSetSize / 1MB))MB: $line")
            }
        }
    } catch {
        Add-Content -LiteralPath $LogFile -Value "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') monitor error: $($_.Exception.Message)"
    }

    $sample++

    # Sleep in one-second steps so that the monitor ends soon after the stop file appears.
    for ($i = 0; $i -lt $IntervalSeconds -and -not (Test-Path -LiteralPath $StopFile); $i++) {
        Start-Sleep -Seconds 1
    }
}

Add-Content -LiteralPath $LogFile -Value "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') monitor stopped"
