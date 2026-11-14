[CmdletBinding()]
param(
    [ValidateRange(1, 5)]
    [int]$CompileCycles = 2,
    [switch]$RunUnitTests,
    [string]$OutputPath = 'artifacts/dev-logs/backend-lifecycle.json'
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$temporaryDirectory = Join-Path $projectRoot '.tmp'
New-Item -ItemType Directory -Path $temporaryDirectory -Force | Out-Null
$backendProcessIds = @(Get-NetTCPConnection -LocalPort 8080 -State Listen |
    Select-Object -ExpandProperty OwningProcess -Unique)
if ($backendProcessIds.Count -ne 1) { throw 'Expected one backend listening on 8080' }
$backendProcessId = $backendProcessIds[0]
$backendProcess = Get-Process -Id $backendProcessId
$jcmd = Join-Path (Split-Path -Parent $backendProcess.Path) 'jcmd.exe'
$backendLog = Get-ChildItem (Join-Path $projectRoot 'artifacts/dev-logs') -Filter 'backend-*.stdout.log' |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $backendLog) { throw 'Backend startup log not found' }
$restartProperty = @(& $jcmd $backendProcessId VM.system_properties |
    Where-Object { $_ -match '^spring.devtools.restart.enabled=' })
if ($LASTEXITCODE -ne 0 -or $restartProperty -notcontains 'spring.devtools.restart.enabled=false') {
    throw 'DevTools restart must be disabled as a JVM system property'
}

function Get-BackendSnapshot([string]$Phase) {
    $listeners = @(Get-NetTCPConnection -LocalPort 8080 -State Listen |
        Select-Object -ExpandProperty OwningProcess -Unique)
    if ($listeners.Count -ne 1 -or $listeners[0] -ne $backendProcessId) {
        throw "Backend process changed during $Phase"
    }
    $dump = @(& $jcmd $backendProcessId Thread.print -l)
    if ($LASTEXITCODE -ne 0) { throw 'Thread snapshot failed' }
    $watchers = @($dump | Where-Object { $_ -match '^"File Watcher"' }).Count
    $starts = @(Select-String -LiteralPath $backendLog.FullName -SimpleMatch 'Started AccountingApplication in').Count
    $health = Invoke-RestMethod 'http://127.0.0.1:8080/actuator/health' -TimeoutSec 10
    $admin = Invoke-WebRequest 'http://127.0.0.1:8080/v1/admin/ledgers' -Headers @{ 'X-User-Name' = 'admin' } -TimeoutSec 10
    if ($watchers -ne 0 -or $starts -ne 1 -or $health.status -ne 'UP' -or $admin.StatusCode -ne 200) {
        throw "Unexpected backend lifecycle state during $Phase (watchers=$watchers, starts=$starts)"
    }
    [pscustomobject]@{ phase = $Phase; processId = $backendProcessId; watcherThreads = $watchers
        applicationStarts = $starts; health = $health.status; adminHttpStatus = $admin.StatusCode }
}

$snapshots = [System.Collections.Generic.List[object]]::new()
$snapshots.Add((Get-BackendSnapshot 'initial'))
Push-Location $projectRoot
try {
    for ($cycle = 1; $cycle -le $CompileCycles; $cycle++) {
        & .\mvnw.cmd -q -DskipTests compile *> (Join-Path $temporaryDirectory "backend-lifecycle-compile-$cycle.log")
        if ($LASTEXITCODE -ne 0) { throw "Compilation failed on cycle $cycle" }
        # Force a classpath timestamp change even when Maven's incremental compile has no source changes.
        (Get-Item 'target/classes/com/example/accounting/AccountingApplication.class').LastWriteTime = Get-Date
        Start-Sleep -Seconds 2
        $snapshots.Add((Get-BackendSnapshot "compile-$cycle"))
    }
    $unitTests = 0
    if ($RunUnitTests) {
        $suites = @('com.example.accounting.reporting.BalanceProjectionWorkerTest',
            'com.example.accounting.reporting.BalanceProjectionServiceTest',
            'com.example.accounting.Stage4BackendPerformanceTest')
        & .\mvnw.cmd -q '-Dtest=BalanceProjectionWorkerTest,BalanceProjectionServiceTest,Stage4BackendPerformanceTest' test `
            *> (Join-Path $temporaryDirectory 'backend-lifecycle-unit-tests.log')
        if ($LASTEXITCODE -ne 0) { throw 'Targeted unit tests failed' }
        foreach ($suite in $suites) {
            [xml]$report = Get-Content -LiteralPath "target/surefire-reports/TEST-$suite.xml" -Raw
            if ([int]$report.testsuite.failures -ne 0 -or [int]$report.testsuite.errors -ne 0) {
                throw "Unit suite failed: $suite"
            }
            $unitTests += [int]$report.testsuite.tests
        }
        $snapshots.Add((Get-BackendSnapshot 'after-unit-tests'))
    }
    Start-Sleep -Seconds 2
    $cpuBefore = (Get-Process -Id $backendProcessId).TotalProcessorTime.TotalMilliseconds
    $timer = [System.Diagnostics.Stopwatch]::StartNew()
    Start-Sleep -Seconds 5
    $elapsedMs = $timer.Elapsed.TotalMilliseconds
    $cpuMs = (Get-Process -Id $backendProcessId).TotalProcessorTime.TotalMilliseconds - $cpuBefore
    $cpuPercent = 100 * $cpuMs / $elapsedMs / [Environment]::ProcessorCount
    $evidence = [pscustomobject]@{ time = (Get-Date).ToString('o'); restartSystemProperty = $restartProperty[0]
        processId = $backendProcessId; compileCycles = $CompileCycles; passedUnitTests = $unitTests
        springTestContextStarted = $false; snapshots = $snapshots.ToArray()
        idleSampleMs = [math]::Round($elapsedMs, 2); idleCpuMs = [math]::Round($cpuMs, 2)
        idleCpuPercent = [math]::Round($cpuPercent, 3); logicalProcessors = [Environment]::ProcessorCount }
    $destination = Join-Path $projectRoot $OutputPath
    New-Item -ItemType Directory -Path (Split-Path -Parent $destination) -Force | Out-Null
    $evidence | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $destination -Encoding utf8
    $evidence | ConvertTo-Json -Depth 5 -Compress
} finally {
    Pop-Location
}
