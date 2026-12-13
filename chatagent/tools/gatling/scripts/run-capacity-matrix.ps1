param(
    [ValidateSet('Calibration', 'Formal', 'Sensitivity', 'All', 'Single', 'Baseline')]
    [string]$Mode = 'All',
    [ValidateSet('B0', 'B1', 'B2', 'B3')][string]$MatrixRow = 'B3',
    [ValidateSet(1, 2, 3)][int]$Repetition = 1,
    [ValidateSet(300, 1200, 3000)][int]$StubLatencyMs = 300,
    [ValidateSet(5, 10, 20, 40, 60)][int]$ConcurrentUsers = 20,
    [ValidateSet('Calibration', 'Formal', 'Sensitivity')]
    [string]$SinglePurpose = 'Formal',
    [switch]$PreflightOnly,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'limiter-run-support.ps1')
if ($PreflightOnly -and $Mode -ne 'Baseline') {
    throw '-PreflightOnly is only valid with -Mode Baseline.'
}
$artifactRoot = Join-Path $PSScriptRoot '..\artifacts'
$common = Join-Path $PSScriptRoot 'new-run-artifacts.ps1'
$validator = Join-Path $PSScriptRoot 'validate-run-artifacts.ps1'
$settler = Join-Path $PSScriptRoot 'settle-run-artifacts.ps1'

$rows = [ordered]@{
    B0 = @{ agent = 5; pool = 10; poll = 500; batch = 10 }
    B1 = @{ agent = 20; pool = 10; poll = 500; batch = 10 }
    B2 = @{ agent = 20; pool = 30; poll = 500; batch = 10 }
    B3 = @{ agent = 20; pool = 30; poll = 100; batch = 50 }
}

function Get-Percentile([long[]]$Values, [double]$Quantile) {
    if (-not $Values -or $Values.Count -eq 0) { return $null }
    $sorted = @($Values | Sort-Object)
    $index = [math]::Max(0, [math]::Ceiling($Quantile * $sorted.Count) - 1)
    [long]$sorted[$index]
}

function Get-QueueTotals {
    $queues = @(Get-ChatAgentQueueSnapshot)
    if ($queues.Count -eq 1 -and $queues[0] -is [System.Array]) {
        $queues = @($queues[0])
    }
    $ready = 0L
    $unacknowledged = 0L
    $validQueues = 0
    foreach ($queue in $queues) {
        if ($null -ne $queue.PSObject.Properties['messages_ready'] -and
            $null -ne $queue.PSObject.Properties['messages_unacknowledged']) {
            $ready += [long]$queue.messages_ready
            $unacknowledged += [long]$queue.messages_unacknowledged
            $validQueues++
        }
    }
    if ($validQueues -eq 0) {
        $shape = @($queues | ForEach-Object { $_.GetType().FullName + ':' + ($_.PSObject.Properties.Name -join ',') }) -join ';'
        throw "RabbitMQ observation contained no queue records (count=$($queues.Count), shape=$shape)."
    }
    [ordered]@{
        ready = $ready
        unacknowledged = $unacknowledged
    }
}

function Invoke-CapacityRun {
    param([string]$Purpose, [string]$RowName, [int]$Repeat, [int]$LatencyMs,
          [int]$Users, [int]$HoldSeconds)

    $row = $rows[$RowName]
    $runDirectory = & $common -Scenario 'ChatTurnCapacitySimulation' -Profile 'capacity-test' `
        -EntryEnabled:$false -AgentRunEnabled:$false -AgentRunMax $null `
        -OverrideSource 'run-capacity-matrix.ps1/fixed-protocol' -Protocol 'formal-v1' `
        -ExperimentPurpose $Purpose -MatrixRow $RowName -Repetition $Repeat `
        -ConcurrentUsers $Users -HoldSeconds $HoldSeconds -StubLatencyMs $LatencyMs `
        -AgentConcurrency $row.agent -HikariMaximumPoolSize $row.pool `
        -OutboxPollIntervalMs $row.poll -OutboxBatchSize $row.batch `
        -WorkloadVersion 'single-turn-closed-v3' -DryRun:$DryRun |
        Select-Object -Last 1
    if ($DryRun) { return $runDirectory }

    # The initialized manifest is validated before any backend or load process starts.
    & $validator -RunDirectory $runDirectory | Out-Null
    $paths = Get-ChatAgentPaths
    Import-ChatAgentLocalEnvironment $paths.EnvironmentFile
    $env:Path = "$env:JAVA_HOME\bin;$env:Path"
    $env:SPRING_PROFILES_ACTIVE = 'capacity-test'
    $env:CHATAGENT_RATE_LIMIT_ENTRY_ENABLED = 'false'
    $env:CHATAGENT_RATE_LIMIT_AGENT_RUN_ENABLED = 'false'
    $env:CHATAGENT_MQ_CONSUMERS_AGENT_CONCURRENCY = [string]$row.agent
    $env:CHATAGENT_MQ_CONSUMERS_AGENT_PREFETCH = [string]$row.agent
    $env:SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE = [string]$row.pool
    $env:CHATAGENT_MQ_OUTBOX_POLL_INTERVAL_MS = [string]$row.poll
    $env:CHATAGENT_MQ_OUTBOX_BATCH_SIZE = [string]$row.batch
    $env:CHATAGENT_CAPACITY_TEST_MOCK_TTFT_MS = [string][int]($LatencyMs / 3)
    $env:CHATAGENT_CAPACITY_TEST_MOCK_STREAM_TOTAL_MS = [string][int]($LatencyMs - ($LatencyMs / 3))
    $env:CHATAGENT_LOAD_CONCURRENT_USERS = [string]$Users
    $env:CHATAGENT_LOAD_HOLD_SECONDS = [string]$HoldSeconds
    $env:CHATAGENT_E2E_AWAIT_SECONDS = [string]([math]::Max(30, [math]::Ceiling($LatencyMs / 1000) + 20))
    $env:CHATAGENT_LOAD_USER_PREFIX = 'capacity-' + ([guid]::NewGuid().ToString('N').Substring(0, 12))
    $env:CHATAGENT_TURN_OUTCOME_PATH = Join-Path $runDirectory 'gatling-turn-outcomes.json'
    $env:CHATAGENT_TURN_SAMPLES_PATH = Join-Path $runDirectory 'turn-samples.json'
    $backend = $null
    $gatling = $null
    $failure = $null
    $resources = [System.Collections.Generic.List[object]]::new()
    $queueSamples = [System.Collections.Generic.List[object]]::new()
    $port = 8080
    $intendedMockTtftMs = [int]($LatencyMs / 3)
    $intendedMockStreamMs = [int]($LatencyMs - ($LatencyMs / 3))
    try {
        Initialize-ChatAgentLoadStack | Out-Null
        Assert-ChatAgentLoadStackClean | Out-Null
        $jar = Get-ChatAgentBackendJar $paths.MavenRoot
        $backend = Start-ChatAgentTestBackend -JarPath $jar -MavenRoot $paths.MavenRoot `
            -RunDirectory $runDirectory -Port $port -LogPrefix 'backend'
        @{ schemaVersion = 1; ownedPids = @($backend.Id); cleanupVerified = $false } |
            ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $runDirectory 'processes.json')
        Wait-ChatAgentHealth $port

        $intendedConfig = @{
            profile              = 'capacity-test'
            agentConcurrency     = $row.agent
            agentPrefetch        = $row.agent
            hikariMaximumPoolSize = $row.pool
            outboxPollIntervalMs = $row.poll
            outboxBatchSize      = $row.batch
            mockTtftMs           = $intendedMockTtftMs
            mockStreamTotalMs    = $intendedMockStreamMs
            entryEnabled         = $false
            agentRunEnabled      = $false
        }
        $snapshot = Get-ChatAgentCapacityConfigFromLog (Join-Path $runDirectory 'backend.out.log')
        $mismatches = @(Test-ChatAgentCapacityConfigSnapshot -Actual $snapshot -Intended $intendedConfig -Fields @($intendedConfig.Keys))
        if ($mismatches.Count -gt 0) {
            throw ('Backend effective configuration does not match the intended matrix row: ' + ($mismatches -join '; '))
        }
        if ((Get-ChatAgentRedisCardinality) -ne 0) { throw 'Redis permit set was not empty before capacity run.' }

        $gatlingArgs = @('-q', '-f', 'tools\gatling\pom.xml', 'gatling:test',
            '-Dgatling.simulationClass=com.yulong.chatagent.load.ChatTurnCapacitySimulation',
            "-DbaseUrl=http://localhost:$port", "-DconcurrentUsers=$Users", "-DholdSeconds=$HoldSeconds")
        $maven = Join-Path $paths.MavenRoot 'mvnw.cmd'
        $exitCodePath = Join-Path $runDirectory 'gatling-exit-code.txt'
        $quotedArguments = @($gatlingArgs | ForEach-Object { "'" + $_.Replace("'", "''") + "'" }) -join ' '
        $mavenCommand = "& '" + $maven.Replace("'", "''") + "' $quotedArguments; " +
            "`$code = `$LASTEXITCODE; Set-Content -LiteralPath '" + $exitCodePath.Replace("'", "''") +
            "' -Value `$code; exit `$code"
        $encodedCommand = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($mavenCommand))
        $gatling = Start-Process -FilePath 'powershell.exe' `
            -ArgumentList @('-NoProfile', '-NonInteractive', '-EncodedCommand', $encodedCommand) `
            -WorkingDirectory $paths.MavenRoot -WindowStyle Hidden `
            -RedirectStandardOutput (Join-Path $runDirectory 'gatling.out.log') `
            -RedirectStandardError (Join-Path $runDirectory 'gatling.err.log') -PassThru
        $watch = [System.Diagnostics.Stopwatch]::StartNew()
        while (-not $gatling.HasExited) {
            $backend.Refresh()
            $resources.Add([ordered]@{
                    elapsedMs = $watch.ElapsedMilliseconds
                    backendWorkingSetBytes = $backend.WorkingSet64
                    backendCpuTotalMs = [math]::Round($backend.TotalProcessorTime.TotalMilliseconds, 3)
                    availableMemoryBytes = (Get-CimInstance Win32_OperatingSystem).FreePhysicalMemory * 1024
                })
            $queue = Get-QueueTotals
            $queueSamples.Add([ordered]@{ elapsedMs = $watch.ElapsedMilliseconds; ready = $queue.ready; unacknowledged = $queue.unacknowledged })
            Start-Sleep -Seconds 1
            $gatling.Refresh()
        }
        $gatling.WaitForExit()
        $gatling.Refresh()
        if (-not (Test-Path -LiteralPath $exitCodePath)) { throw 'Gatling child did not record an exit code.' }
        $gatlingExitCode = [int](Get-Content -Raw -LiteralPath $exitCodePath)
        Add-Content -LiteralPath (Join-Path $runDirectory 'run.log') -Value ('gatlingExitCode=' + $gatlingExitCode)
        if ($gatlingExitCode -ne 0) { throw 'ChatTurnCapacitySimulation failed.' }

        $drained = $false
        foreach ($attempt in 1..60) {
            $queue = Get-QueueTotals
            if ($queue.ready -eq 0 -and $queue.unacknowledged -eq 0 -and
                (Get-ChatAgentRedisCardinality) -eq 0) { $drained = $true; break }
            Start-Sleep -Seconds 1
        }
        $outcomes = Get-Content -Raw -LiteralPath $env:CHATAGENT_TURN_OUTCOME_PATH | ConvertFrom-Json
        $samplesDoc = Get-Content -Raw -LiteralPath $env:CHATAGENT_TURN_SAMPLES_PATH | ConvertFrom-Json
        $samples = @($samplesDoc.samples | ForEach-Object { [long]$_ })
        $completion = if ([long]$outcomes.submitted -eq 0) { 0.0 } else { [double]$outcomes.successful / [double]$outcomes.submitted }
        $ko = Get-GatlingGlobalKoPercent (Join-Path $runDirectory 'gatling.out.log')
        $finalQueue = Get-QueueTotals
        $finalPermits = Get-ChatAgentRedisCardinality
        $p50 = Get-Percentile $samples 0.50
        $p95 = Get-Percentile $samples 0.95
        $p99 = Get-Percentile $samples 0.99
        @{ schemaVersion = 1; samples = @($queueSamples); finalReady = $finalQueue.ready; finalUnacknowledged = $finalQueue.unacknowledged } |
            ConvertTo-Json -Depth 8 | Set-Content -LiteralPath (Join-Path $runDirectory 'queue.json')
        @{ schemaVersion = 1; samples = @($resources); logicalProcessorCount = [Environment]::ProcessorCount; coLocatedLoadGenerator = $true } |
            ConvertTo-Json -Depth 8 | Set-Content -LiteralPath (Join-Path $runDirectory 'resources.json')
        @{ schemaVersion = 1; redis = [ordered]@{ finalPermitCardinality = $finalPermits }; fixture = @(); circuit = @(); latency = [ordered]@{ p50Ms = $p50; p95Ms = $p95; p99Ms = $p99 } } |
            ConvertTo-Json -Depth 8 | Set-Content -LiteralPath (Join-Path $runDirectory 'observations.json')
        $reportability = Get-CapacityReportability -Purpose $Purpose -P95Ms $p95 `
            -Drained:$drained -CompletionRatio $completion -GatlingKoPercent $ko `
            -FinalInFlight ([long]$outcomes.finalInFlight) `
            -InvalidSuccessAfterFailedCheck ([long]$outcomes.invalidSuccessAfterFailedCheck)
        @{ schemaVersion = 1; submitted = [long]$outcomes.submitted; successful = [long]$outcomes.successful; terminalFailed = [long]$outcomes.terminalFailed; timedOut = [long]$outcomes.timedOut; interrupted = [long]$outcomes.interrupted; finalInFlight = [long]$outcomes.finalInFlight; reconciled = [bool]$outcomes.reconciled; completionRatio = $completion; gatlingKoPercent = $ko; invalidSuccessAfterFailedCheck = [long]$outcomes.invalidSuccessAfterFailedCheck; reportable = $false; reason = "legacy-diagnostic-$($reportability.reason)" } |
            ConvertTo-Json -Depth 6 | Set-Content -LiteralPath (Join-Path $runDirectory 'result.json')
    } catch {
        $failure = $_
        Add-Content -LiteralPath (Join-Path $runDirectory 'run.log') -Value ('failureType=' + $_.Exception.GetType().Name)
        Add-Content -LiteralPath (Join-Path $runDirectory 'run.log') -Value ('failureId=' + $_.FullyQualifiedErrorId)
        Add-Content -LiteralPath (Join-Path $runDirectory 'run.log') -Value ('failureLocation=' + $_.InvocationInfo.ScriptLineNumber)
    } finally {
        Stop-ChatAgentOwnedProcesses @($gatling, $backend)
        $remaining = -1
        if ($gatling) {
            try { Remove-ChatAgentTestUsersByPrefix $env:CHATAGENT_LOAD_USER_PREFIX } catch { if (-not $failure) { $failure = $_ } }
            $remaining = Invoke-ChatAgentSqlScalar "SELECT COUNT(*) FROM t_user WHERE deleted = FALSE AND username LIKE '$($env:CHATAGENT_LOAD_USER_PREFIX)-%';"
        }
        $cleanupVerified = -not [bool](Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue) -and $remaining -eq 0
        @{ schemaVersion = 1; ownedPids = @(); cleanupVerified = $cleanupVerified } |
            ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $runDirectory 'processes.json')
        $manifestPath = Join-Path $runDirectory 'manifest.json'
        $manifest = Get-Content -Raw -LiteralPath $manifestPath | ConvertFrom-Json
        $manifest.completedAt = (Get-Date).ToUniversalTime().ToString('o')
        $manifest | ConvertTo-Json -Depth 10 | Set-Content -LiteralPath $manifestPath
        if ($failure) {
            @{ schemaVersion = 1; submitted = 0; successful = 0; terminalFailed = 0; timedOut = 0; interrupted = 0; finalInFlight = 0; reconciled = $true; completionRatio = 1.0; gatlingKoPercent = 100.0; invalidSuccessAfterFailedCheck = 0; reportable = $false; reason = 'runner-failure' } |
                ConvertTo-Json -Depth 6 | Set-Content -LiteralPath (Join-Path $runDirectory 'result.json')
        }
        & $settler -RunDirectory $runDirectory | Out-Null
        Remove-Item Env:CHATAGENT_TURN_OUTCOME_PATH,Env:CHATAGENT_TURN_SAMPLES_PATH,Env:CHATAGENT_LOAD_USER_PREFIX -ErrorAction SilentlyContinue
    }
    if ($failure) { throw $failure }
    $runDirectory
}

# BP-D07: the Baseline mode orchestrates Smoke / Preflight / Formal from this entry, but every
# attempt executes in its own runner process with its own runId-as-prefix. The entry owns the
# clean-git gate, the 12-minute attempt cap, failure records and final summary. A timeout may
# only kill the verified descendant tree of the runner this entry started (BP-B06): never a PID
# read back from a file, never a listener found by port.
$baselinePort = 8080
$baselineAttemptTimeoutMs = 720000

function Write-BaselineCampaignJson {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)]$Document,
        [int]$Depth = 8
    )
    $json = ($Document | ConvertTo-Json -Depth $Depth) -replace "`r`n", "`n"
    [System.IO.File]::WriteAllText($Path, $json, (New-Object System.Text.UTF8Encoding($false)))
}

function Test-BaselineWorktreeClean([string]$RepositoryRoot) {
    $status = @(& git -C $RepositoryRoot status --porcelain)
    if ($LASTEXITCODE -ne 0) { throw "git status failed with exit code $LASTEXITCODE under '$RepositoryRoot'." }
    $status.Count -eq 0
}

function Get-BaselineGitHead([string]$RepositoryRoot) {
    $head = ((& git -C $RepositoryRoot rev-parse HEAD) -join '').Trim()
    if ($LASTEXITCODE -ne 0 -or $head -cnotmatch '^[0-9a-f]{40}$') {
        throw "Baseline campaign cannot attribute a build: git HEAD is unavailable under '$RepositoryRoot'."
    }
    $head
}

function New-BaselineWrapperBody {
    <#
    .SYNOPSIS
        Builds the per-attempt watchdog script that owns exactly one runner process tree (BP-B06).
    .DESCRIPTION
        The wrapper starts the runner, records its PID, waits under a hard deadline, and on timeout
        terminates the OS-verified child tree with taskkill /T /F. It only kills a live process whose
        parent is this wrapper and which was created after this attempt started, so a reused PID, a
        foreign listener on the backend port, or a finished attempt's PID is never targeted. The
        wrapper always writes the runner exit code (or 124 with timedOut=true) to a sentinel the entry
        reads back, because PowerShell 5.1 cannot reliably surface a detached child's exit code. The
        child handle is cached before any HasExited poll and WaitForExit is called before ExitCode is
        read, because a released handle yields a null ExitCode whose [int] cast silently becomes 0.
    #>
    param(
        [Parameter(Mandatory = $true)][string]$RunnerScript,
        [Parameter(Mandatory = $true)][string]$ArgumentLine,
        [Parameter(Mandatory = $true)][string]$RunDirectory,
        [Parameter(Mandatory = $true)][string]$WorkingDirectory,
        [Parameter(Mandatory = $true)][datetime]$StartedAfter,
        [Parameter(Mandatory = $true)][int]$TimeoutMs
    )
    $lines = @(
        "`$ErrorActionPreference = 'Stop'"
        "`$startedAfter = [datetime] '" + $StartedAfter.ToString('o') + "'"
        "`$runner = `$null"
        "`$timedOut = `$false"
        "`$killed = 0"
        "`$killVerified = `$true"
        "`$exitCode = `$null"
        "`$killAttempted = `$false"
        "`$exitCodeRecorded = `$false"
        "`$childPids = @()"
        "`$launchAt = Get-Date"
        "try {"
        "`$runner = Start-Process -FilePath 'powershell.exe' -ArgumentList '" + $ArgumentLine.Replace("'", "''") + "' -WorkingDirectory '" + $WorkingDirectory.Replace("'", "''") + "' -WindowStyle Hidden -PassThru -RedirectStandardOutput '" + (Join-Path $RunDirectory 'runner.out.log').Replace("'", "''") + "' -RedirectStandardError '" + (Join-Path $RunDirectory 'runner.err.log').Replace("'", "''") + "'"
        "`$null = `$runner.Handle"
        "`$runnerPid = `$runner.Id"
        "`$deadline = (Get-Date).AddMilliseconds($TimeoutMs)"
        "while ((-not `$runner.HasExited) -and ((Get-Date) -lt `$deadline)) { Start-Sleep -Milliseconds 1000; `$runner.Refresh() }"
        "if (-not `$runner.HasExited) {"
        "`$live = Get-Process -Id `$runnerPid -ErrorAction SilentlyContinue"
        "if (`$live -and (`$live.ProcessName -inotmatch '^(pwsh|powershell)(.exe)?$' -or `$live.StartTime -lt `$launchAt)) { `$killVerified = `$false; `$killAttempted = `$false } else { `$killAttempted = `$true;"
        "`$descendants = @(Get-CimInstance Win32_Process -Filter ('ParentProcessId=' + `$runnerPid) -ErrorAction SilentlyContinue | Where-Object { `$_.ProcessId -and (`$launchAt -le `$_.CreationDate) -and (`$startedAfter -le `$_.CreationDate) })"
        "`$childPids = @(`$descendants | ForEach-Object { [int]`$_.ProcessId })"
        "if (@(`$childPids).Count -gt 0) { & taskkill.exe /T /F /PID `$childPids[0] 2>&1 | Out-Null; `$killed = `$LASTEXITCODE }"
        "& taskkill.exe /T /F /PID `$runnerPid 2>&1 | Out-Null; if (`$LASTEXITCODE -ne 0) { `$killed = `$LASTEXITCODE }"
        "foreach (`$childPid in `$childPids) { if (Get-Process -Id `$childPid -ErrorAction SilentlyContinue) { `$killVerified = `$false } }"
        "Start-Sleep -Milliseconds 500"
        "if (Get-Process -Id `$runnerPid -ErrorAction SilentlyContinue) { `$killVerified = `$false }"
        "`$timedOut = `$true"
        "`$exitCode = 124"
        "}"
        "} else {"
        "try { `$runner.WaitForExit() } catch { }"
        "`$rawExitCode = `$null"
        "try { `$rawExitCode = `$runner.ExitCode } catch { `$rawExitCode = `$null }"
        "if (`$null -ne `$rawExitCode) { try { `$exitCode = [int]`$rawExitCode; `$exitCodeRecorded = `$true } catch { `$exitCode = `$null } }"
        "}"
        "} catch {"
        "`$exitCode = `$null"
        "`$childPids = @()"
        "}"
        "if (`$null -eq `$childPids) { `$childPids = @() }"
        "`$sentinel = [ordered]@{ schemaVersion = 1; timedOut = `$timedOut; exitCode = `$exitCode; exitCodeRecorded = `$exitCodeRecorded; runnerPid = `$(if (`$runner) { `$runner.Id } else { 0 }); verifiedChildPids = @(`$childPids); taskkillExitCode = `$killed; killAttempted = `$killAttempted; treeKillVerified = (`$killVerified -and `$killed -eq 0) }"
        "if (`$exitCodeRecorded) { `$sentinel.exitCode = [int]`$exitCode } elseif (`$null -ne `$exitCode) { `$sentinel.exitCode = [int]`$exitCode } else { `$sentinel.exitCode = -99; `$sentinel.timedOut = `$false }"
        "[System.IO.File]::WriteAllText((Join-Path '" + $RunDirectory.Replace("'", "''") + "' 'runner-exit.json'), (`$sentinel | ConvertTo-Json -Depth 5), (New-Object System.Text.UTF8Encoding(`$false)))"
        "if (`$exitCodeRecorded) { exit [int]`$exitCode } elseif (`$null -ne `$exitCode) { try { exit [int]`$exitCode } catch { exit 124 } } else { exit 70 }"
    )
    ($lines -join "`r`n")
}

function Test-BaselineAttemptValidity {
    <#
    .SYNOPSIS
        Gate a single attempt before the campaign may start the next stage (BP-B06 / AC-06).
    #>
    param(
        [Parameter(Mandatory = $true)][string]$RunDirectory,
        [Parameter(Mandatory = $true)][string]$RunId,
        [Parameter(Mandatory = $true)][string]$Purpose,
        [Parameter(Mandatory = $true)][string]$BatchId
    )
    $issues = [System.Collections.Generic.List[string]]::new()
    $sentinelPath = Join-Path $RunDirectory 'runner-exit.json'
    $sentinel = $null
    if (-not (Test-Path -LiteralPath $sentinelPath -PathType Leaf)) {
        $issues.Add('EXIT_SENTINEL_MISSING')
    } else {
        try { $sentinel = Get-Content -Raw -LiteralPath $sentinelPath | ConvertFrom-Json }
        catch { $issues.Add('EXIT_SENTINEL_INVALID_JSON') }
        if ($sentinel) {
            $recorded = Get-BaselineJsonProperty $sentinel 'exitCodeRecorded'
            if (-not [bool]$recorded) { $issues.Add('EXIT_CODE_NOT_RECORDED') }
            if ([bool](Get-BaselineJsonProperty $sentinel 'timedOut')) { $issues.Add('ATTEMPT_TIMED_OUT') }
            if ([bool](Get-BaselineJsonProperty $sentinel 'killAttempted') -and
                -not [bool](Get-BaselineJsonProperty $sentinel 'treeKillVerified')) {
                $issues.Add('TREE_KILL_NOT_VERIFIED')
            }
        }
    }
    $baselinePath = Join-Path $RunDirectory 'baseline.json'
    if (-not (Test-Path -LiteralPath $baselinePath -PathType Leaf)) {
        $issues.Add('BASELINE_MISSING')
        return @($issues)
    }
    $baseline = $null
    try { $baseline = Get-Content -Raw -LiteralPath $baselinePath | ConvertFrom-Json }
    catch { $issues.Add('BASELINE_INVALID_JSON') }
    if (-not $baseline) {
        $issues.Add('BASELINE_NOT_AN_OBJECT')
        return @($issues)
    }
    if (@(Get-Member -InputObject $baseline -MemberType NoteProperty).Count -eq 0) { $issues.Add('BASELINE_NOT_AN_OBJECT') }
    if ([string](Get-BaselineJsonProperty $baseline 'schemaVersion') -cne '4') { $issues.Add('BASELINE_SCHEMA_VERSION') }
    if ([string](Get-BaselineJsonProperty $baseline 'runId') -cne $RunId) { $issues.Add('BASELINE_RUN_ID_MISMATCH') }
    if ([string](Get-BaselineJsonProperty $baseline 'batchId') -cne $BatchId) { $issues.Add('BASELINE_BATCH_MISMATCH') }
    if ([string](Get-BaselineJsonProperty $baseline 'purpose') -cne $Purpose) { $issues.Add('BASELINE_PURPOSE_MISMATCH') }
    foreach ($field in @('cleanupVerified', 'evidenceValid', 'exitCode')) {
        if ($null -eq (Get-BaselineJsonProperty $baseline $field)) { $issues.Add('BASELINE_FIELD_NULL_' + $field) }
    }
    if (-not [bool](Get-BaselineJsonProperty $baseline 'cleanupVerified')) { $issues.Add('CLEANUP_UNVERIFIED') }
    if (-not [bool](Get-BaselineJsonProperty $baseline 'evidenceValid')) { $issues.Add('EVIDENCE_INVALID') }
    $runnerExit = Get-BaselineJsonProperty $baseline 'exitCode'
    if ($null -ne $runnerExit -and [int]$runnerExit -ne 0) { $issues.Add('RUNNER_EXIT_NONZERO') }
    @($issues)
}

function Invoke-BaselineAttempt {
    param(
        [Parameter(Mandatory = $true)][string]$Purpose,
        [Parameter(Mandatory = $true)][int]$Repetition,
        [Parameter(Mandatory = $true)][int]$Users,
        [Parameter(Mandatory = $true)][int]$Seconds,
        [Parameter(Mandatory = $true)][string]$BatchId
    )
    $runId = 'capacity-' + ([guid]::NewGuid().ToString('N').Substring(0, 12))
    $runDirectory = Join-Path $artifactRoot $runId
    New-Item -ItemType Directory -Force -Path $runDirectory | Out-Null
    $runnerScript = Join-Path $PSScriptRoot 'baseline-runner.ps1'
    if (-not (Test-Path -LiteralPath $runnerScript -PathType Leaf)) {
        throw "Baseline runner script is missing: $runnerScript"
    }
    $startedAfter = (Get-Date)
    $argumentLine = (@(
        '-NoProfile', '-NonInteractive', '-File', ('"' + $runnerScript.Replace("'", "''") + '"'),
        '-Purpose', ('"' + $Purpose + '"'), '-RunId', ('"' + $runId + '"'), '-BatchId', ('"' + $BatchId + '"'),
        '-Repetition', ('"' + [string]$Repetition + '"'), '-Users', ('"' + [string]$Users + '"'),
        '-Seconds', ('"' + [string]$Seconds + '"'),
        '-RunDirectory', ('"' + $runDirectory.Replace("'", "''") + '"'),
        '-Port', ('"' + [string]$baselinePort + '"')
    )) -join ' '
    $wrapperBody = New-BaselineWrapperBody -RunnerScript $runnerScript -ArgumentLine $argumentLine `
        -RunDirectory $runDirectory -WorkingDirectory $PSScriptRoot -StartedAfter $startedAfter `
        -TimeoutMs $baselineAttemptTimeoutMs
    $wrapperPath = Join-Path $runDirectory 'baseline-wrapper.ps1'
    [System.IO.File]::WriteAllText($wrapperPath, $wrapperBody, (New-Object System.Text.UTF8Encoding($false)))
    $encodedWrapper = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes(
        "& '" + $wrapperPath.Replace("'", "''") + "'`nexit `$LASTEXITCODE"))

    # Synchronous child invocation: PowerShell 5.1 sets $LASTEXITCODE from the wrapper's exit code,
    # which is itself the recorded runner exit code. The wrapper never outlives this call.
    # -OutputFormat Text keeps the child from serializing progress records as CLIXML on the stream the parent parses.
    & powershell.exe -NoProfile -NonInteractive -WindowStyle Hidden -OutputFormat Text -EncodedCommand $encodedWrapper
    $wrapperExitCode = $LASTEXITCODE

    $exitCode = $null
    $timedOut = $false
    $sentinelPath = Join-Path $runDirectory 'runner-exit.json'
    if (Test-Path -LiteralPath $sentinelPath -PathType Leaf) {
        try {
            $sentinel = Get-Content -Raw -LiteralPath $sentinelPath | ConvertFrom-Json
            if ([bool](Get-BaselineJsonProperty $sentinel 'exitCodeRecorded')) {
                $exitCode = [int](Get-BaselineJsonProperty $sentinel 'exitCode')
            }
            $timedOut = [bool](Get-BaselineJsonProperty $sentinel 'timedOut')
        } catch { $exitCode = $null }
    }
    # Only the wrapper-recorded runner code is authoritative: no fallback (not even the wrapper's
    # own exit code, and never a guessed value) may be reported as the runner result (BP-B06).

    $baseline = $null
    $baselinePath = Join-Path $runDirectory 'baseline.json'
    if (Test-Path -LiteralPath $baselinePath -PathType Leaf) {
        try { $baseline = Get-Content -Raw -LiteralPath $baselinePath | ConvertFrom-Json } catch { $baseline = $null }
    }
    [pscustomobject]@{
        Purpose    = $Purpose
        Repetition = $Repetition
        Users      = $Users
        Seconds    = $Seconds
        RunId      = $runId
        Directory  = $runDirectory
        ExitCode   = $exitCode
        WrapperExitCode = $wrapperExitCode
        TimedOut   = $timedOut
        Invalid    = @(Test-BaselineAttemptValidity -RunDirectory $runDirectory -RunId $runId -Purpose $Purpose -BatchId $BatchId)
        Baseline   = $baseline
    }
}

function Invoke-BaselineCampaign {
    # BP-06: the campaign window is measured from entry, not from when the summary is written after the attempts.
    $campaignStartedAtUtc = (Get-Date).ToUniversalTime().ToString('o')
    $repositoryRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..\..\..')).Path
    $gitHead = Get-BaselineGitHead $repositoryRoot
    $worktreeClean = Test-BaselineWorktreeClean $repositoryRoot
    # Windows mirror baseline-runner.ps1 protocolWindows (Smoke 1/60, Preflight 5/60, Formal
    # 20/300); the single-turn closed v3 driver accepts one turn per user, so Smoke stays at 1 user.
    $stages = @(
        [pscustomobject]@{ Purpose = 'Smoke';     Repetition = 1; Users = 1;  Seconds = 60 }
        [pscustomobject]@{ Purpose = 'Preflight'; Repetition = 1; Users = 5;  Seconds = 60 }
    )
    if (-not $PreflightOnly) {
        foreach ($repetition in 1..3) {
            $stages += [pscustomobject]@{ Purpose = 'Formal'; Repetition = $repetition; Users = 20; Seconds = 300 }
        }
    }
    $paths = Get-ChatAgentPaths
    $jar = $null
    $jarSha256 = $null
    try { $jar = Get-ChatAgentBackendJar $paths.MavenRoot } catch { if (-not $DryRun) { throw } }
    if ($jar) { $jarSha256 = (Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash.ToLowerInvariant() }

    if ($DryRun) {
        Write-Output ('BASELINE_DRYRUN gitHead=' + $gitHead + ' worktreeClean=' + $worktreeClean + ' jar=' + $jar)
        Write-Output ('BASELINE_DRYRUN attemptTimeoutMs=' + $baselineAttemptTimeoutMs +
            ' timeoutAction=verified-runner-tree-kill attemptValidation=cleanupVerified+evidenceValid+exitCode')
        foreach ($stage in $stages) {
            Write-Output ('BASELINE_DRYRUN stage=' + $stage.Purpose + ' repetition=' + $stage.Repetition +
                ' users=' + $stage.Users + ' seconds=' + $stage.Seconds + ' port=' + $baselinePort)
        }
        Write-Output 'BASELINE_DRYRUN: no run directory, backend, driver, settlement, or publication step executed.'
        return
    }

    if (-not $PreflightOnly -and -not $worktreeClean) {
        throw 'Formal baseline requires a clean git worktree (BP-D06/BP-06); run -Mode Baseline -PreflightOnly on a dirty tree instead.'
    }
    if (-not $env:JAVA_HOME) { throw 'JAVA_HOME is not set for the baseline campaign (PK-001).' }
    $javaRoot = $env:JAVA_HOME -replace '\\bin\\?$', ''
    if (-not (Test-Path -LiteralPath (Join-Path $javaRoot 'bin\java.exe') -PathType Leaf)) {
        throw "JAVA_HOME must be a JDK root containing bin\\java.exe (PK-001): $env:JAVA_HOME"
    }
    if (Get-NetTCPConnection -LocalPort $baselinePort -State Listen -ErrorAction SilentlyContinue) {
        throw "Port $baselinePort already has a listener; the baseline campaign refuses to run over a foreign backend."
    }

    $stageName = if ($PreflightOnly) { 'preflight' } else { 'formal' }
    $batchId = 'b0-' + $stageName + '-' + (Get-Date -Format 'yyyyMMddHHmmss')
    Write-Output ('BASELINE_CAMPAIGN_START batchId=' + $batchId + ' stage=' + $stageName + ' jarSha256=' + $jarSha256)
    $attempts = [System.Collections.Generic.List[object]]::new()
    $stoppedEarly = $false
    foreach ($stage in $stages) {
        $attempt = Invoke-BaselineAttempt -Purpose $stage.Purpose -Repetition $stage.Repetition `
            -Users $stage.Users -Seconds $stage.Seconds -BatchId $batchId
        $attempts.Add($attempt)
        $invalidReasons = @($attempt.Invalid)
        Write-Output ('BASELINE_ATTEMPT purpose=' + $attempt.Purpose + ' repetition=' + $attempt.Repetition +
            ' runId=' + $attempt.RunId + ' exitCode=' + $attempt.ExitCode + ' timedOut=' + $attempt.TimedOut +
            ' invalid=' + ($invalidReasons -join ','))
        $stopReason = if ($invalidReasons.Count -gt 0) { 'attempt-invalid' } else { 'attempt-failed' }
        if ($attempt.ExitCode -ne 0 -or $invalidReasons.Count -gt 0) {
            $stoppedEarly = $true
            Write-Output ('BASELINE_CAMPAIGN_STOPPED reason=' + $stopReason +
                ' stage=' + $attempt.Purpose + ' invalid=' + ($invalidReasons -join ',') +
                ' directory=' + $attempt.Directory +
                ' (failed attempts are retained; a replacement requires a new batchId)')
            break
        }
    }

    $verdict = $null
    $rejection = $null
    $formalAttempts = @($attempts | Where-Object { $_.Purpose -eq 'Formal' })
    if (-not $PreflightOnly -and -not $stoppedEarly -and $formalAttempts.Count -eq 3) {
        try {
            $verdict = Assert-BaselinePublication -Directories @($formalAttempts | ForEach-Object { $_.Directory })
        } catch {
            $rejection = (($_.Exception.Message -split "`r?`n") -join ' ')
        }
    }

    $summary = [ordered]@{
        schemaVersion = 1
        batchId = $batchId
        stage = $stageName
        gitHead = $gitHead
        worktreeClean = $worktreeClean
        jarSha256 = $jarSha256
        port = $baselinePort
        attemptTimeoutMs = $baselineAttemptTimeoutMs
        stoppedEarly = $stoppedEarly
        startedAt = $campaignStartedAtUtc
        finishedAt = (Get-Date).ToUniversalTime().ToString('o')
        attempts = @($attempts | ForEach-Object {
            $baseline = $_.Baseline
            [ordered]@{
                purpose           = $_.Purpose
                repetition        = $_.Repetition
                users             = $_.Users
                seconds           = $_.Seconds
                runId             = $_.RunId
                directory         = $_.Directory
                exitCode          = $_.ExitCode
                wrapperExitCode   = $_.WrapperExitCode
                timedOut          = $_.TimedOut
                invalidIssues     = @($_.Invalid)
                cleanupVerified   = if ($baseline) { [bool]$baseline.cleanupVerified } else { $false }
                evidenceValid     = if ($baseline) { [bool]$baseline.evidenceValid } else { $false }
                performancePassed = if ($baseline) { [bool]$baseline.performancePassed } else { $false }
                windowTps         = if ($baseline) { [double]$baseline.windowTps } else { $null }
                submitted         = if ($baseline) { [long]$baseline.submitted } else { $null }
                successful        = if ($baseline) { [long]$baseline.successful } else { $null }
            }
        })
        publishable = ($null -ne $verdict)
        medianWindowTps = if ($verdict) { $verdict.median } else { $null }
        minWindowTps = if ($verdict) { $verdict.min } else { $null }
        maxWindowTps = if ($verdict) { $verdict.max } else { $null }
        allPerformancePassed = if ($verdict) { [bool]$verdict.allPerformancePassed } else { $null }
        publicationRejection = $rejection
    }
    New-Item -ItemType Directory -Force -Path $artifactRoot | Out-Null
    $campaignPath = Join-Path $artifactRoot ('baseline-campaign-' + $batchId + '.json')
    Write-BaselineCampaignJson -Path $campaignPath -Document $summary

    if ($verdict) {
        Write-Output ('BASELINE_PUBLICATION_PASS batchId=' + $verdict.batchId + ' medianTps=' + $verdict.median +
            ' minTps=' + $verdict.min + ' maxTps=' + $verdict.max + ' allPerformancePassed=' + $verdict.allPerformancePassed)
    } elseif ($rejection) {
        Write-Output ('BASELINE_PUBLICATION_REJECTED ' + $rejection)
    }
    Write-Output ('BASELINE_CAMPAIGN_RECORD ' + $campaignPath)
    if ($stoppedEarly -or $rejection) { exit 1 }
}

if ($Mode -eq 'Baseline') {
    . (Join-Path $PSScriptRoot 'baseline-publication.ps1')
    Invoke-BaselineCampaign
    return
}

$runs = [System.Collections.Generic.List[object]]::new()
if ($Mode -in @('Calibration', 'All')) {
    foreach ($users in @(5, 10, 20, 40, 60)) { $runs.Add(@('calibration', 'B3', 1, 300, $users, 60)) }
}
if ($Mode -in @('Formal', 'All')) {
    foreach ($row in @('B0', 'B1', 'B2', 'B3')) { foreach ($repeat in 1..3) { $runs.Add(@('causal-ab', $row, $repeat, 300, 20, 300)) } }
}
if ($Mode -in @('Sensitivity', 'All')) {
    foreach ($latency in @(1200, 3000)) { foreach ($repeat in 1..3) { $runs.Add(@('sensitivity', 'B3', $repeat, $latency, 20, 300)) } }
}
if ($Mode -eq 'Single') {
    $purpose = switch ($SinglePurpose) {
        'Calibration' { 'calibration' }
        'Formal' { 'causal-ab' }
        'Sensitivity' { 'sensitivity' }
    }
    $hold = if ($purpose -eq 'calibration') { 60 } else { 300 }
    $runs.Add(@($purpose, $MatrixRow, $Repetition, $StubLatencyMs, $ConcurrentUsers, $hold))
}

foreach ($run in $runs) {
    Invoke-CapacityRun -Purpose $run[0] -RowName $run[1] -Repeat $run[2] `
        -LatencyMs $run[3] -Users $run[4] -HoldSeconds $run[5]
}
