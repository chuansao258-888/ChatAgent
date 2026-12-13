# BP-06 / AC-06 / BP-D12 offline contract for publish-baseline-v4.ps1.
# Synthetic temp fixtures only: no Docker, backend, provider, network or real artifacts.

$ErrorActionPreference = 'Stop'
$publisher = Join-Path $PSScriptRoot 'publish-baseline-v4.ps1'
$workspace = Join-Path $env:TEMP ('chatagent-publish-baseline-v4-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $workspace -Force | Out-Null

$Invariant = [System.Globalization.CultureInfo]::InvariantCulture
$WorkloadVersion = 'single-turn-closed-v4'
$GitHead = 'c6ccc833967ef2c30af20b1454a17834fbe27486'
$JarSha = '301655c06799763a5a673f6efaa236b9712c4bed3043e8aaa0290d7ee092f93f'
$SourceSha = 'e6a4ba2777e4789f1292012343931d30038e5a59bb49db6de0b5bdec0d140a98'
$MainBatch = 'b0-formal-20261214000000'
$MainStartedAt = '2026-12-14T00:00:00.0000000Z'
$MainFinishedAt = '2026-12-14T00:25:00.0000000Z'
$BenchmarkSentinel = "# Historical v3 benchmark results`n`nThis file must remain byte-identical.`n"

function Write-TextFile {
    param([string]$Path, [string]$Text)
    $lfText = $Text -replace "`r`n", "`n"
    [System.IO.File]::WriteAllText($Path, $lfText, (New-Object System.Text.UTF8Encoding($false)))
}

function Write-JsonFile {
    param([string]$Path, $Document)
    $text = ($Document | ConvertTo-Json -Depth 30) -replace "`r`n", "`n"
    if (-not $text.EndsWith("`n")) { $text += "`n" }
    Write-TextFile $Path $text
}

$script:JsonDateKindSupported = $null
function ConvertFrom-JsonPreserveStrings {
    param([string]$Text)
    if ($null -eq $script:JsonDateKindSupported) {
        $command = Get-Command ConvertFrom-Json -ErrorAction SilentlyContinue
        $script:JsonDateKindSupported = ($null -ne $command -and $command.Parameters.ContainsKey('DateKind'))
    }
    if ($script:JsonDateKindSupported) {
        return ($Text | ConvertFrom-Json -DateKind String)
    }
    return ($Text | ConvertFrom-Json)
}

function Read-JsonFile {
    param([string]$Path)
    return (ConvertFrom-JsonPreserveStrings ([System.IO.File]::ReadAllText($Path)))
}

function Get-FileSha256 {
    param([string]$Path)
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $stream = [System.IO.File]::OpenRead($Path)
        try { $hash = $sha.ComputeHash($stream) } finally { $stream.Dispose() }
    } finally {
        $sha.Dispose()
    }
    return ([System.BitConverter]::ToString($hash) -replace '-', '').ToLowerInvariant()
}

function Assert-Utf8NoBomLf {
    param([string]$Path)
    $bytes = [System.IO.File]::ReadAllBytes($Path)
    if ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF) {
        throw "File '$Path' starts with a UTF-8 BOM."
    }
    for ($index = 0; $index -lt $bytes.Length; $index++) {
        if ($bytes[$index] -eq 0x0D) { throw "File '$Path' contains a CR byte." }
    }
    $strict = New-Object System.Text.UTF8Encoding($false, $true)
    [void]$strict.GetString($bytes)
}

function Test-BytesEqual {
    param([byte[]]$Left, [byte[]]$Right)
    if ($Left.Length -ne $Right.Length) { return $false }
    for ($index = 0; $index -lt $Left.Length; $index++) {
        if ($Left[$index] -ne $Right[$index]) { return $false }
    }
    return $true
}

function New-B0Config {
    return [ordered]@{
        agentConcurrency      = 5
        agentPrefetch         = 5
        hikariMaximumPoolSize = 10
        outboxPollIntervalMs  = 500
        outboxBatchSize       = 10
        mockTtftMs            = 100
        mockStreamTotalMs     = 200
        entryEnabled          = $false
        agentRunEnabled       = $false
    }
}

function New-AttemptArtifacts {
    param(
        [string]$ArtifactRoot,
        [string]$BatchId,
        [string]$Purpose,
        [int]$Repetition,
        [int]$Users,
        [int]$Seconds,
        [string]$RunId,
        [double]$WindowTps,
        [int]$Submitted,
        [int]$Successful,
        [int]$TerminalFailed,
        [int]$DeliveryFailed,
        [int]$DurableSuccessful,
        [int]$TimedOut = 0,
        [int]$Interrupted = 0,
        [int]$FinalInFlight = 0,
        [int]$SetupFailed = 0,
        [int]$TailCompleted = 0,
        [double]$CompletionRatio = 1.0,
        [double]$KoPercent = 0.0,
        [int]$HttpP50 = 129,
        [int]$HttpP95 = 145,
        [int]$HttpP99 = 177,
        [int]$FirstP50 = 1709,
        [int]$FirstP95 = 2038,
        [int]$FirstP99 = 2125,
        [int]$DoneP50 = 1709,
        [int]$DoneP95 = 2039,
        [int]$DoneP99 = 2126
    )
    $directory = Join-Path $ArtifactRoot $RunId
    New-Item -ItemType Directory -Path $directory -Force | Out-Null
    $config = New-B0Config

    $plannerCalls = $Submitted
    $finalCalls = $Submitted
    $plannerNanos = [long]$plannerCalls * 107720000L
    $finalNanos = [long]$finalCalls * 414000000L
    $poolPeak = if ($Purpose -ceq 'Formal') { 6 } elseif ($Purpose -ceq 'Preflight') { 5 } else { 0 }
    $windowSeconds = if ($Purpose -ceq 'Smoke') { 1 } else { $Seconds }
    $backendCpuMs = [long][math]::Max(1, $Submitted * 108)
    $backendCpuMsPerSecond = [math]::Round([double]$backendCpuMs / [double][math]::Max(1, $Seconds), 3)

    $resources = [ordered]@{
        resourceSampleCount      = 307
        poolSampleCount          = 307
        backendCpuMs             = $backendCpuMs
        backendCpuMsPerSecond    = $backendCpuMsPerSecond
        logicalProcessors        = 16
        peakBackendWorkingSetBytes = 1353506816
        minAvailableMemoryBytes  = 1627025408
        finalReady               = 0
        finalUnacknowledged      = 0
        finalPermits             = 0
        finalPendingOutbox       = 0
        drained                  = $true
        hikariMaximumPoolSize    = 10
        poolPeakActive           = $poolPeak
        poolPeakPending          = 0
        poolLastActive           = 0
        poolLastIdle             = 10
        poolLastPending          = 0
        retentionDays            = 7
        retentionCoversRun       = $true
        plannerCalls             = $plannerCalls
        decisionCalls            = 0
        finalCalls               = $finalCalls
        plannerNanos             = $plannerNanos
        decisionNanos            = 0
        finalNanos               = $finalNanos
    }

    $manifest = [ordered]@{
        schemaVersion   = 1
        runId           = $RunId
        batchId         = $BatchId
        purpose         = $Purpose
        repetition      = $Repetition
        profile         = 'capacity-test'
        protocol        = 'baseline-v1'
        workloadVersion = $WorkloadVersion
        matrixRow       = 'B0'
        users           = $Users
        seconds         = $Seconds
        port            = 8080
        startedAt       = $MainStartedAt
        completedAt     = $MainFinishedAt
        git             = [ordered]@{ commit = $GitHead; dirty = $false }
        sourceSha       = $SourceSha
        jarSha256       = $JarSha
        machine         = [ordered]@{
            logicalProcessorCount    = 16
            totalPhysicalMemoryBytes = [long] 17024741376
            osVersion                = '10.0.26300'
        }
        config          = $config
        safety          = [ordered]@{ realProviderCredentialRead = $false }
        outcome         = [ordered]@{
            status            = 'completed'
            exitCode          = 0
            evidenceValid     = $true
            performancePassed = $true
            windowTps         = $WindowTps
            cleanupVerified   = $true
        }
        artifacts       = @(
            'manifest.json', 'run.log', 'processes.json', 'baseline.json',
            'backend.out.log', 'backend.err.log', 'runner.out.log', 'runner.err.log',
            'injection.json', 'turn-ledger.jsonl', 'resources.json', 'pool.jsonl', 'evidence.json'
        )
    }

    $baseline = [ordered]@{
        schemaVersion     = 4
        batchId           = $BatchId
        runId             = $RunId
        repetition        = $Repetition
        purpose           = $Purpose
        sourceSha         = $SourceSha
        jarSha256         = $JarSha
        users             = $Users
        seconds           = $Seconds
        cleanupVerified   = $true
        exitCode          = 0
        evidenceValid     = $true
        performancePassed = $true
        windowTps         = $WindowTps
        submitted         = $Submitted
        successful        = $Successful
        config            = $config
    }

    $evidence = [ordered]@{
        schemaVersion     = 1
        workloadVersion   = $WorkloadVersion
        purpose           = $Purpose
        prefix            = $RunId
        port              = 8080
        users             = $Users
        declaredSeconds   = $Seconds
        windowSeconds     = $windowSeconds
        windowStartMs     = 1797170248855
        windowEndMs       = 1797170555482
        koPercent         = $KoPercent
        submitted         = $Submitted
        successful        = $Successful
        terminalFailed    = $TerminalFailed
        deliveryFailed    = $DeliveryFailed
        durableSuccessful = $DurableSuccessful
        timedOut          = $TimedOut
        interrupted       = $Interrupted
        finalInFlight     = $FinalInFlight
        setupFailed       = $SetupFailed
        entered           = $Submitted
        tailCompleted     = $TailCompleted
        windowTps         = $WindowTps
        completionRatio   = $CompletionRatio
        percentiles       = [ordered]@{
            http      = [ordered]@{ p50 = $HttpP50; p95 = $HttpP95; p99 = $HttpP99 }
            firstText = [ordered]@{ p50 = $FirstP50; p95 = $FirstP95; p99 = $FirstP99 }
            done      = [ordered]@{ p50 = $DoneP50; p95 = $DoneP95; p99 = $DoneP99 }
        }
        reconciled        = $true
        performancePassed = $true
        resources         = $resources
    }

    $processes = [ordered]@{
        ownedPids       = @()
        schemaVersion   = 1
        cleanupVerified = $true
    }

    Write-JsonFile (Join-Path $directory 'manifest.json') $manifest
    Write-JsonFile (Join-Path $directory 'baseline.json') $baseline
    Write-JsonFile (Join-Path $directory 'evidence.json') $evidence
    Write-JsonFile (Join-Path $directory 'processes.json') $processes

    $record = [ordered]@{
        purpose           = $Purpose
        repetition        = $Repetition
        users             = $Users
        seconds           = $Seconds
        runId             = $RunId
        directory         = $directory
        exitCode          = 0
        wrapperExitCode   = 0
        timedOut          = $false
        invalidIssues     = @()
        cleanupVerified   = $true
        evidenceValid     = $true
        performancePassed = $true
        windowTps         = $WindowTps
        submitted         = $Submitted
        successful        = $Successful
    }
    return [pscustomobject]@{ Directory = $directory; Record = $record }
}

function New-CampaignFixture {
    param([string]$ArtifactRoot, [switch]$IncludeSiblingCampaign)
    $specs = @(
        @{ Purpose = 'Smoke'; Repetition = 1; Users = 1; Seconds = 60; RunId = 'capacity-a00000000001'
           WindowTps = 0.0; Submitted = 1; Successful = 1; TerminalFailed = 0; DeliveryFailed = 0
           Durable = 1; Tail = 1; Completion = 1.0; HttpP50 = 287; HttpP95 = 287; HttpP99 = 287
           FirstP50 = 1278; FirstP95 = 1278; FirstP99 = 1278; DoneP50 = 1278; DoneP95 = 1278; DoneP99 = 1278 }
        @{ Purpose = 'Preflight'; Repetition = 1; Users = 5; Seconds = 60; RunId = 'capacity-a00000000002'
           WindowTps = 4.5; Submitted = 275; Successful = 275; TerminalFailed = 0; DeliveryFailed = 0
           Durable = 275; Tail = 5; Completion = 1.0 }
        @{ Purpose = 'Formal'; Repetition = 1; Users = 20; Seconds = 300; RunId = 'capacity-a00000000003'
           WindowTps = 10.8; Submitted = 3320; Successful = 3319; TerminalFailed = 1; DeliveryFailed = 1
           Durable = 3320; Tail = 20; Completion = 0.99969879518072291 }
        @{ Purpose = 'Formal'; Repetition = 2; Users = 20; Seconds = 300; RunId = 'capacity-a00000000004'
           WindowTps = 11.2; Submitted = 3402; Successful = 3400; TerminalFailed = 2; DeliveryFailed = 1
           Durable = 3402; Tail = 20; Completion = (3400.0 / 3402.0) }
        @{ Purpose = 'Formal'; Repetition = 3; Users = 20; Seconds = 300; RunId = 'capacity-a00000000005'
           WindowTps = 11.6; Submitted = 3476; Successful = 3474; TerminalFailed = 2; DeliveryFailed = 1
           Durable = 3476; Tail = 20; Completion = (3474.0 / 3476.0) }
    )

    $records = @()
    foreach ($spec in $specs) {
        $built = New-AttemptArtifacts -ArtifactRoot $ArtifactRoot -BatchId $MainBatch `
            -Purpose $spec.Purpose -Repetition $spec.Repetition -Users $spec.Users -Seconds $spec.Seconds `
            -RunId $spec.RunId -WindowTps $spec.WindowTps -Submitted $spec.Submitted -Successful $spec.Successful `
            -TerminalFailed $spec.TerminalFailed -DeliveryFailed $spec.DeliveryFailed `
            -DurableSuccessful $spec.Durable -TailCompleted $spec.Tail -CompletionRatio $spec.Completion `
            -HttpP50 $spec.HttpP50 -HttpP95 $spec.HttpP95 -HttpP99 $spec.HttpP99 `
            -FirstP50 $spec.FirstP50 -FirstP95 $spec.FirstP95 -FirstP99 $spec.FirstP99 `
            -DoneP50 $spec.DoneP50 -DoneP95 $spec.DoneP95 -DoneP99 $spec.DoneP99
        $records += $built.Record
    }

    # median/min/max are the exact values Assert-BaselinePublication returns (rounded to 6 places).
    $sorted = @($specs[2].WindowTps, $specs[3].WindowTps, $specs[4].WindowTps | Sort-Object)
    $campaign = [ordered]@{
        schemaVersion        = 1
        batchId              = $MainBatch
        stage                = 'formal'
        gitHead              = $GitHead
        worktreeClean        = $true
        jarSha256            = $JarSha
        port                 = 8080
        attemptTimeoutMs     = 720000
        stoppedEarly         = $false
        startedAt            = $MainStartedAt
        finishedAt           = $MainFinishedAt
        attempts             = @($records)
        publishable          = $true
        medianWindowTps      = [double] [math]::Round($sorted[1], 6)
        minWindowTps         = [double] [math]::Round($sorted[0], 6)
        maxWindowTps         = [double] [math]::Round($sorted[2], 6)
        allPerformancePassed = $true
        publicationRejection = $null
    }
    $campaignPath = Join-Path $ArtifactRoot 'baseline-campaign-b0-formal-20261214000000.json'
    Write-JsonFile $campaignPath $campaign

    $siblingCampaignPath = $null
    if ($IncludeSiblingCampaign) {
        $siblingBatch = 'b0-preflight-20261214000000'
        $siblingSmoke = New-AttemptArtifacts -ArtifactRoot $ArtifactRoot -BatchId $siblingBatch `
            -Purpose 'Smoke' -Repetition 1 -Users 1 -Seconds 60 -RunId 'capacity-b00000000001' `
            -WindowTps 0.0 -Submitted 1 -Successful 1 -TerminalFailed 0 -DeliveryFailed 0 `
            -DurableSuccessful 1 -TailCompleted 1 -CompletionRatio 1.0 `
            -HttpP50 287 -HttpP95 287 -HttpP99 287 `
            -FirstP50 1278 -FirstP95 1278 -FirstP99 1278 -DoneP50 1278 -DoneP95 1278 -DoneP99 1278
        $siblingPreflight = New-AttemptArtifacts -ArtifactRoot $ArtifactRoot -BatchId $siblingBatch `
            -Purpose 'Preflight' -Repetition 1 -Users 5 -Seconds 60 -RunId 'capacity-b00000000002' `
            -WindowTps 4.5 -Submitted 275 -Successful 275 -TerminalFailed 0 -DeliveryFailed 0 `
            -DurableSuccessful 275 -TailCompleted 5 -CompletionRatio 1.0
        $sibling = [ordered]@{
            schemaVersion        = 1
            batchId              = $siblingBatch
            stage                = 'preflight'
            gitHead              = $GitHead
            worktreeClean        = $true
            jarSha256            = $JarSha
            port                 = 8080
            attemptTimeoutMs     = 720000
            stoppedEarly         = $false
            startedAt            = $MainStartedAt
            finishedAt           = $MainFinishedAt
            attempts             = @($siblingSmoke.Record, $siblingPreflight.Record)
            publishable          = $false
            medianWindowTps      = $null
            minWindowTps         = $null
            maxWindowTps         = $null
            allPerformancePassed = $null
            publicationRejection = $null
        }
        $siblingCampaignPath = Join-Path $ArtifactRoot 'baseline-campaign-b0-preflight-20261214000000.json'
        Write-JsonFile $siblingCampaignPath $sibling
    }

    return [pscustomobject]@{
        CampaignPath        = $campaignPath
        SiblingCampaignPath = $siblingCampaignPath
        Records             = @($records)
    }
}

function New-WorkspaceState {
    param([string]$Name, [switch]$IncludeSiblingCampaign)
    $root = Join-Path $workspace $Name
    $artifactRoot = Join-Path $root 'artifacts'
    New-Item -ItemType Directory -Path $artifactRoot -Force | Out-Null

    $historicalAttempts = @(
        [ordered]@{
            runId = 'chatturncapacitysimulation-20250101-000000-aaaaaaaa'
            purpose = 'causal-ab'; matrixRow = 'B0'; repetition = 1; concurrentUsers = 20
            holdSeconds = 300; stubLatencyMs = 300; workloadVersion = 'single-turn-closed-v3'
            dryRun = $false; invalidClassification = $null; invalidReason = $null; reportable = $true
            resultReason = 'all-reportability-gates-passed'
            artifactDirectory = 'chatturncapacitysimulation-20250101-000000-aaaaaaaa'
            hashesSha256 = ('1' * 64)
            archivedAt = '2026-01-01T00:00:00.0000000Z'
        },
        [ordered]@{
            runId = 'chatturncapacitysimulation-20250102-000000-bbbbbbbb'
            purpose = $null; matrixRow = $null; repetition = $null; concurrentUsers = $null
            holdSeconds = $null; stubLatencyMs = $null; workloadVersion = $null
            dryRun = $true; invalidClassification = $null; invalidReason = $null; reportable = $false
            resultReason = 'dry-run'
            artifactDirectory = 'chatturncapacitysimulation-20250102-000000-bbbbbbbb'
            hashesSha256 = ('2' * 64)
        }
    )
    $historicalRuns = @(
        [ordered]@{
            runId = 'agentcapacitysimulation-20250101-000000-aaaaaaaa'
            scenario = 'AgentCapacitySimulation'; reportable = $false; retainedRaw = $false
            invalidClassification = $null; resultReason = 'dry-run'
            artifactDirectory = 'agentcapacitysimulation-20250101-000000-aaaaaaaa'
            hashesSha256 = ('3' * 64)
            archivedAt = '2026-01-01T00:00:00.0000000Z'
        },
        [ordered]@{
            runId = 'routingresiliencesimulation-20250102-000000-bbbbbbbb'
            scenario = 'RoutingResilienceSimulation'; reportable = $true; retainedRaw = $true
            invalidClassification = $null; resultReason = 'routing-resilience-proved'
            artifactDirectory = 'routingresiliencesimulation-20250102-000000-bbbbbbbb'
            hashesSha256 = ('4' * 64)
        }
    )

    $state = [pscustomobject]@{
        Name             = $Name
        Root             = $root
        ArtifactRoot     = $artifactRoot
        CampaignPath     = $null
        IndexPath        = Join-Path $root 'CAPACITY_RUN_INDEX.json'
        RetentionPath    = Join-Path $root 'ARTIFACT_RETENTION_INDEX.json'
        ReportPath       = Join-Path $root 'BASELINE_V4.md'
        BenchmarkPath    = Join-Path $root 'BENCHMARK_RESULTS.md'
        HistoricalAttempts = $historicalAttempts
        HistoricalRuns   = $historicalRuns
        Fixture          = $null
    }

    Write-JsonFile $state.IndexPath ([ordered]@{
        schemaVersion = 1
        generatedAt   = '2025-01-01T00:00:00.0000000Z'
        attempts      = @($historicalAttempts)
    })
    Write-JsonFile $state.RetentionPath ([ordered]@{
        schemaVersion              = 1
        generatedAt                = '2025-01-01T00:00:00.0000000Z'
        capacityAttemptIndexSha256 = ('0' * 64)
        runs                       = @($historicalRuns)
    })
    Write-TextFile $state.BenchmarkPath $BenchmarkSentinel

    $state.Fixture = New-CampaignFixture -ArtifactRoot $artifactRoot -IncludeSiblingCampaign:$IncludeSiblingCampaign
    $state.CampaignPath = $state.Fixture.CampaignPath
    return $state
}

function Invoke-Publisher {
    param($State)
    return & $publisher -CampaignPath $State.CampaignPath -ArtifactRoot $State.ArtifactRoot `
        -ReportPath $State.ReportPath -IndexPath $State.IndexPath `
        -RetentionIndexPath $State.RetentionPath
}

function Get-StateSnapshot {
    param($State)
    return [pscustomobject]@{
        Index        = Get-FileSha256 $State.IndexPath
        Retention    = Get-FileSha256 $State.RetentionPath
        Benchmark    = Get-FileSha256 $State.BenchmarkPath
        ReportExists = Test-Path -LiteralPath $State.ReportPath -PathType Leaf
    }
}

function Assert-PublisherRejected {
    param([string]$Name, $State, [string]$Token)
    $before = Get-StateSnapshot $State
    $detected = $false
    $detail = ''
    try {
        Invoke-Publisher $State | Out-Null
    } catch {
        $detected = $true
        $detail = $_.Exception.Message
    }
    if (-not $detected) { throw "Publication case '$Name' was accepted; expected rejection containing '$Token'." }
    if ($detail.IndexOf($Token, [System.StringComparison]::Ordinal) -lt 0) {
        throw "Publication case '$Name' failed for the wrong reason. Expected '$Token', got: $detail"
    }
    $after = Get-StateSnapshot $State
    if ($after.ReportExists) { throw "Publication case '$Name' created the report on a rejected run." }
    if ($after.Index -ne $before.Index) { throw "Publication case '$Name' modified the capacity index." }
    if ($after.Retention -ne $before.Retention) { throw "Publication case '$Name' modified the retention index." }
    if ($after.Benchmark -ne $before.Benchmark) { throw "Publication case '$Name' modified the historical benchmark report." }
}

function Assert-HistoricalEntriesPreserved {
    param($State, $IndexDocument, $RetentionDocument)
    for ($index = 0; $index -lt $State.HistoricalAttempts.Count; $index++) {
        $expected = $State.HistoricalAttempts[$index] | ConvertTo-Json -Depth 20 -Compress
        $actual = $IndexDocument.attempts[$index] | ConvertTo-Json -Depth 20 -Compress
        if ($expected -ne $actual) {
            throw "Historical capacity entry #$index was mutated or reordered."
        }
    }
    for ($index = 0; $index -lt $State.HistoricalRuns.Count; $index++) {
        $expected = $State.HistoricalRuns[$index] | ConvertTo-Json -Depth 20 -Compress
        $actual = $RetentionDocument.runs[$index] | ConvertTo-Json -Depth 20 -Compress
        if ($expected -ne $actual) {
            throw "Historical retention entry #$index was mutated or reordered."
        }
    }
}

try {
    # ---------------------------------------------------------------- positive
    $positive = New-WorkspaceState -Name 'positive' -IncludeSiblingCampaign
    $benchmarkBefore = Get-FileSha256 $positive.BenchmarkPath
    $output = @(Invoke-Publisher $positive)
    $outputText = ($output -join "`n")
    $publishedPattern = '^BASELINE_V4_PUBLISHED batchId=' + [regex]::Escape($MainBatch) +
        ' indexSha256=([0-9a-f]{64}) retentionSha256=([0-9a-f]{64})$'
    if ($outputText -notmatch $publishedPattern) {
        throw "Publisher did not print the required publication line. Got: $outputText"
    }
    $declaredIndexSha = $Matches[1]
    $declaredRetentionSha = $Matches[2]

    foreach ($path in @($positive.ReportPath, $positive.IndexPath, $positive.RetentionPath)) {
        if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "Positive publication did not create '$path'." }
        Assert-Utf8NoBomLf $path
    }

    $indexBytesSha = Get-FileSha256 $positive.IndexPath
    $retentionBytesSha = Get-FileSha256 $positive.RetentionPath
    if ($declaredIndexSha -cne $indexBytesSha) {
        throw "Published index hash $declaredIndexSha does not match the exact file bytes $indexBytesSha."
    }
    if ($declaredRetentionSha -cne $retentionBytesSha) {
        throw "Published retention hash $declaredRetentionSha does not match the exact file bytes $retentionBytesSha."
    }

    $indexDocument = Read-JsonFile $positive.IndexPath
    $retentionDocument = Read-JsonFile $positive.RetentionPath
    if ($retentionDocument.capacityAttemptIndexSha256 -cne $indexBytesSha) {
        throw 'Retention index does not bind the exact capacity index file hash.'
    }

    $report = [System.IO.File]::ReadAllText($positive.ReportPath)
    $reportIndexMatch = [regex]::Match($report, '(?m)^\|\s*`CAPACITY_RUN_INDEX\.json`\s*\|\s*`([0-9a-f]{64})`')
    if (-not $reportIndexMatch.Success -or $reportIndexMatch.Groups[1].Value -cne $indexBytesSha) {
        throw 'BASELINE_V4.md does not declare the exact capacity index SHA-256.'
    }
    $reportRetentionMatch = [regex]::Match($report, '(?m)^\|\s*`ARTIFACT_RETENTION_INDEX\.json`\s*\|\s*`([0-9a-f]{64})`')
    if (-not $reportRetentionMatch.Success -or $reportRetentionMatch.Groups[1].Value -cne $retentionBytesSha) {
        throw 'BASELINE_V4.md does not declare the exact retention index SHA-256.'
    }

    # 2 historical capacity + 5 main + 2 sibling preflight attempts.
    if (@($indexDocument.attempts).Count -ne 9) {
        throw "Capacity index should hold 9 entries but holds $(@($indexDocument.attempts).Count)."
    }
    if (@($retentionDocument.runs).Count -ne 9) {
        throw "Retention index should hold 9 entries but holds $(@($retentionDocument.runs).Count)."
    }
    Assert-HistoricalEntriesPreserved $positive $indexDocument $retentionDocument

    $v4Attempts = @($indexDocument.attempts | Where-Object { $_.workloadVersion -ceq $WorkloadVersion })
    if ($v4Attempts.Count -ne 7) {
        throw "Capacity index should hold 7 v4 attempts but holds $($v4Attempts.Count)."
    }
    $reportable = @($v4Attempts | Where-Object { $_.reportable -eq $true })
    if ($reportable.Count -ne 3) {
        throw "Only the three formal repetitions may be reportable, but $($reportable.Count) entries are."
    }
    foreach ($runId in @('capacity-a00000000003', 'capacity-a00000000004', 'capacity-a00000000005')) {
        if (-not (@($reportable | Where-Object { $_.runId -ceq $runId }).Count -eq 1)) {
            throw "Formal runId '$runId' is missing from the reportable set."
        }
    }
    $v4Runs = @($retentionDocument.runs | Where-Object { $_.runId -like 'capacity-a*' -or $_.runId -like 'capacity-b*' })
    if ($v4Runs.Count -ne 7) { throw 'Retention index lost a v4 attempt.' }

    foreach ($required in @(
        '# Baseline v4 B0',
        'single-turn-closed-v4',
        'Median window TPS',
        'Formal reconciliation and throughput',
        'First-Text P50/P95/P99 ms',
        'deliveryFailed',
        'Smoke and Preflight verification',
        'Tracked v4 denominator',
        'PK-013', 'PK-014', 'PK-015', 'PK-018', 'PK-019',
        'BP-D11',
        'Tracked index integrity'
    )) {
        if ($report.IndexOf($required, [System.StringComparison]::Ordinal) -lt 0) {
            throw "BASELINE_V4.md is missing required content '$required'."
        }
    }
    if ((Get-FileSha256 $positive.BenchmarkPath) -ne $benchmarkBefore) {
        throw 'Positive publication modified the historical BENCHMARK_RESULTS.md.'
    }

    # Repeat publication must be byte-for-byte identical.
    $reportBytes = [System.IO.File]::ReadAllBytes($positive.ReportPath)
    $indexBytes = [System.IO.File]::ReadAllBytes($positive.IndexPath)
    $retentionBytes = [System.IO.File]::ReadAllBytes($positive.RetentionPath)
    $secondOutput = @(Invoke-Publisher $positive)
    $secondOutputText = ($secondOutput -join "`n")
    if ($secondOutputText -cne $outputText) {
        throw 'Repeated publication changed the printed publication line.'
    }
    if (-not (Test-BytesEqual $reportBytes ([System.IO.File]::ReadAllBytes($positive.ReportPath)))) {
        throw 'Repeated publication changed BASELINE_V4.md bytes.'
    }
    if (-not (Test-BytesEqual $indexBytes ([System.IO.File]::ReadAllBytes($positive.IndexPath)))) {
        throw 'Repeated publication changed CAPACITY_RUN_INDEX.json bytes.'
    }
    if (-not (Test-BytesEqual $retentionBytes ([System.IO.File]::ReadAllBytes($positive.RetentionPath)))) {
        throw 'Repeated publication changed ARTIFACT_RETENTION_INDEX.json bytes.'
    }
    Assert-Utf8NoBomLf $positive.ReportPath
    Assert-Utf8NoBomLf $positive.IndexPath
    Assert-Utf8NoBomLf $positive.RetentionPath

    # ------------------------------------------------------------- negatives
    $negativeCases = @(
        @{ Name = 'stage-preflight'; Token = 'CAMPAIGN_STAGE'; Mutate = {
                param($s) $c = Read-JsonFile $s.CampaignPath; $c.stage = 'preflight'; Write-JsonFile $s.CampaignPath $c } }
        @{ Name = 'stopped-early'; Token = 'CAMPAIGN_STOPPED'; Mutate = {
                param($s) $c = Read-JsonFile $s.CampaignPath; $c.stoppedEarly = $true; Write-JsonFile $s.CampaignPath $c } }
        @{ Name = 'mixed-batch'; Token = 'BATCH_MISMATCH'; Mutate = {
                param($s)
                $directory = $s.Fixture.Records[3].Directory
                $manifest = Read-JsonFile (Join-Path $directory 'manifest.json')
                $manifest.batchId = 'b0-formal-other'
                Write-JsonFile (Join-Path $directory 'manifest.json') $manifest
                $baseline = Read-JsonFile (Join-Path $directory 'baseline.json')
                $baseline.batchId = 'b0-formal-other'
                Write-JsonFile (Join-Path $directory 'baseline.json') $baseline } }
        @{ Name = 'preflight-mix-in'; Token = 'CAMPAIGN_ATTEMPT_PROTOCOL'; Mutate = {
                param($s) $c = Read-JsonFile $s.CampaignPath; $c.attempts[2].purpose = 'Preflight'; Write-JsonFile $s.CampaignPath $c } }
        @{ Name = 'tampered-evidence-tps'; Token = 'CAMPAIGN_TAMPER'; Mutate = {
                param($s)
                $path = Join-Path $s.Fixture.Records[2].Directory 'evidence.json'
                $e = Read-JsonFile $path; $e.windowTps = [double]$e.windowTps + 5; Write-JsonFile $path $e } }
        @{ Name = 'tampered-manifest-jar'; Token = 'CAMPAIGN_TAMPER'; Mutate = {
                param($s)
                $path = Join-Path $s.Fixture.Records[2].Directory 'manifest.json'
                $m = Read-JsonFile $path; $m.jarSha256 = ('e' * 64); Write-JsonFile $path $m } }
        @{ Name = 'tampered-workload-version'; Token = 'CAMPAIGN_TAMPER'; Mutate = {
                param($s)
                $path = Join-Path $s.Fixture.Records[2].Directory 'manifest.json'
                $m = Read-JsonFile $path; $m.workloadVersion = 'single-turn-closed-v3'; Write-JsonFile $path $m } }
        @{ Name = 'missing-evidence'; Token = 'CAMPAIGN_ARTIFACT_MISSING'; Mutate = {
                param($s) Remove-Item -LiteralPath (Join-Path $s.Fixture.Records[2].Directory 'evidence.json') -Force } }
        @{ Name = 'missing-directory'; Token = 'CAMPAIGN_ATTEMPT_DIRECTORY'; Mutate = {
                param($s) Remove-Item -LiteralPath $s.Fixture.Records[2].Directory -Recurse -Force } }
        @{ Name = 'cleanup-failure'; Token = 'CAMPAIGN_TAMPER'; Mutate = {
                param($s)
                $path = Join-Path $s.Fixture.Records[2].Directory 'processes.json'
                $p = Read-JsonFile $path; $p.cleanupVerified = $false; Write-JsonFile $path $p } }
    )

    foreach ($case in $negativeCases) {
        $state = New-WorkspaceState -Name ('negative-' + $case.Name)
        & $case.Mutate $state
        Assert-PublisherRejected $case.Name $state $case.Token
    }

    Write-Output 'PUBLISH_BASELINE_V4_PASS'
} finally {
    $resolved = [System.IO.Path]::GetFullPath($workspace)
    $tempRoot = [System.IO.Path]::GetFullPath($env:TEMP)
    if (-not $resolved.StartsWith($tempRoot + [System.IO.Path]::DirectorySeparatorChar,
            [System.StringComparison]::OrdinalIgnoreCase)) {
        throw 'Refusing to clean a publish-baseline-v4 test path outside the OS temp directory.'
    }
    if (Test-Path -LiteralPath $resolved) { Remove-Item -LiteralPath $resolved -Recurse -Force }
}