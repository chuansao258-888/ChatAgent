# BP-D07 single baseline attempt lifecycle (P1-B). One dedicated runner process owns the v4
# manifest, the isolated stack gates, one backend, the driver, settlement, cleanup and baseline.json.
param(
    [Parameter(Mandatory = $true)][ValidateSet('Smoke', 'Preflight', 'Formal')][string]$Purpose,
    [Parameter(Mandatory = $true)][string]$RunId,
    [Parameter(Mandatory = $true)][string]$BatchId,
    [Parameter(Mandatory = $true)][ValidateRange(1, 3)][int]$Repetition,
    [Parameter(Mandatory = $true)][ValidateRange(1, 1000)][int]$Users,
    [Parameter(Mandatory = $true)][ValidateRange(1, 900)][int]$Seconds,
    [Parameter(Mandatory = $true)][string]$RunDirectory,
    [ValidateRange(1024, 65535)][int]$Port = 8080
)

$ErrorActionPreference = 'Stop'

foreach ($supportScript in @(
    'limiter-run-support.ps1',
    'load-stack-isolation.ps1',
    'turn-reconciliation.ps1',
    'baseline-accounting.ps1',
    'baseline-monitor.ps1',
    'baseline-driver.ps1',
    'baseline-settlement.ps1',
    'baseline-publication.ps1',
    'baseline-resources.ps1')) {
    . (Join-Path $PSScriptRoot $supportScript)
}

$protocolWindows = @{
    Smoke     = @(1, 60)
    Preflight = @(5, 60)
    Formal    = @(20, 300)
}
$baselineB0Config = [ordered]@{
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

function Write-BaselineJsonFile {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)]$Document,
        [int]$Depth = 8
    )
    $json = ($Document | ConvertTo-Json -Depth $Depth) -replace "`r`n", "`n"
    [System.IO.File]::WriteAllText($Path, $json, (New-Object System.Text.UTF8Encoding($false)))
}

function Add-BaselineRunLog {
    param([Parameter(Mandatory = $true)][string]$Message)
    $line = (Get-Date).ToUniversalTime().ToString('o') + ' ' + $Message
    Add-Content -LiteralPath (Join-Path $RunDirectory 'run.log') -Value $line
}

# run.log keeps only single-line, length-bounded diagnostics: exception text can embed SQL
# literals carrying generated usernames, so raw multiline messages never reach the log.
function Get-BaselineSafeText {
    param($Value)
    $text = ([string]$Value) -replace '[^\P{C}\n]', ' '
    $text = ($text -split "`r?`n") -join ' ' -replace ' {2,}', ' '
    $text = $text.Trim()
    if ($text.Length -gt 300) { $text.Substring(0, 300) } else { $text }
}

# Backend readiness is not the same as a healthy /health: the ApplicationRunner writes the
# BP_CAPACITY_CONFIG snapshot and the pool sampler writes pool.jsonl only after startup. Readiness
# therefore requires all three signals inside one absolute deadline, and only booleans are logged.
function Wait-BaselineBackendReady {
    param(
        [Parameter(Mandatory = $true)]$Backend,
        [Parameter(Mandatory = $true)][int]$Port,
        [Parameter(Mandatory = $true)][string]$LogPath,
        [Parameter(Mandatory = $true)][string]$PoolPath,
        [Parameter(Mandatory = $true)][int]$TimeoutSeconds
    )
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    $healthy = $false
    $configured = $false
    $sampling = $false
    while ($true) {
        if ($Backend.HasExited) {
            throw "Backend process exited before readiness (healthy=$healthy configured=$configured sampling=$sampling)."
        }
        if (-not $healthy) {
            try {
                $response = Invoke-WebRequest -Uri "http://localhost:$Port/health" -UseBasicParsing -TimeoutSec 2
                if ($response.StatusCode -eq 200) { $healthy = $true }
            } catch {
                # Health endpoint is still warming; only the bounded deadline decides failure.
            }
        }
        if ($healthy -and -not $configured -and (Test-Path -LiteralPath $LogPath -PathType Leaf)) {
            $configured = [bool](Select-String -LiteralPath $LogPath -Pattern 'BP_CAPACITY_CONFIG' -SimpleMatch -Quiet)
        }
        if ($healthy -and $configured -and -not $sampling -and (Test-Path -LiteralPath $PoolPath -PathType Leaf)) {
            $sampling = (Get-Item -LiteralPath $PoolPath).Length -gt 0L
        }
        if ($healthy -and $configured -and $sampling) { return }
        if ((Get-Date) -ge $deadline) {
            throw "Backend readiness incomplete within $TimeoutSeconds seconds (healthy=$healthy configured=$configured sampling=$sampling)."
        }
        Start-Sleep -Seconds 1
    }
}

function Get-BaselineGitHead([string]$RepositoryRoot) {
    $head = (& git -C $RepositoryRoot rev-parse HEAD) -join ''
    $head = $head.Trim()
    if ($LASTEXITCODE -ne 0 -or $head -cnotmatch '^[0-9a-f]{40}$') {
        throw "Baseline attempt cannot attribute a build: git HEAD is unavailable under '$RepositoryRoot'."
    }
    $head
}

function Test-BaselineWorktreeClean([string]$RepositoryRoot) {
    $status = @(& git -C $RepositoryRoot status --porcelain)
    if ($LASTEXITCODE -ne 0) { throw "git status failed with exit code $LASTEXITCODE under '$RepositoryRoot'." }
    $status.Count -eq 0
}

function Get-BaselineSourceSha([string]$RepositoryRoot) {
    $listing = @(& git -C $RepositoryRoot -c core.quotepath=off ls-files -s)
    if ($LASTEXITCODE -ne 0) { throw "git ls-files failed with exit code $LASTEXITCODE under '$RepositoryRoot'." }
    $normalized = ($listing | ForEach-Object { $_.TrimEnd() }) -join "`n"
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try { $hash = $sha.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($normalized)) }
    finally { $sha.Dispose() }
    ($hash | ForEach-Object { $_.ToString('x2') }) -join ''
}

$expectedWindow = $protocolWindows[$Purpose]
if ($Users -ne $expectedWindow[0] -or $Seconds -ne $expectedWindow[1]) {
    throw "Baseline protocol violation: $Purpose requires $($expectedWindow[0]) users for $($expectedWindow[1]) seconds, got $Users/$Seconds."
}
if ($RunId -cnotmatch '^capacity-[0-9a-f]{12}$') {
    throw "Baseline run id must match ^capacity-[0-9a-f]{12}$ (the user prefix authority)."
}
if ($BatchId -cnotmatch '^[a-z0-9][a-z0-9-]{7,127}$') {
    throw "Baseline batch id '$BatchId' must be 8-128 lowercase alphanumeric or hyphen characters."
}
$prefix = $RunId
$repositoryRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..\..\..')).Path
New-Item -ItemType Directory -Force -Path $RunDirectory | Out-Null
# CapacityPoolSampler rejects a relative or non-existent capacity.evidence-dir, so the runner
# publishes the resolved absolute directory only.
$runDirectory = (Resolve-Path -LiteralPath $RunDirectory).Path

$paths = Get-ChatAgentPaths
if (-not $env:JAVA_HOME) { throw 'JAVA_HOME is not set for the baseline runner (PK-001).' }
$javaHome = $env:JAVA_HOME -replace '\\bin\\?$', ''
if (-not (Test-Path -LiteralPath (Join-Path $javaHome 'bin\java.exe') -PathType Leaf)) {
    throw "JAVA_HOME does not point at a JDK root containing bin\\java.exe: $env:JAVA_HOME"
}
$env:JAVA_HOME = $javaHome
$env:Path = "$javaHome\bin;$env:Path"

$gitHead = Get-BaselineGitHead $repositoryRoot
$worktreeClean = Test-BaselineWorktreeClean $repositoryRoot
if ($Purpose -eq 'Formal' -and -not $worktreeClean) {
    throw 'Formal baseline attempts require a clean git worktree; only Smoke/Preflight may run on a dirty tree.'
}
$sourceSha = Get-BaselineSourceSha $repositoryRoot
if ($sourceSha -cnotmatch '^[0-9a-f]{64}$') { throw 'Baseline source SHA-256 computation did not produce lowercase hex.' }
$jar = Get-ChatAgentBackendJar $paths.MavenRoot
$jarSha256 = (Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash.ToLowerInvariant()
if ($jarSha256 -cnotmatch '^[0-9a-f]{64}$') { throw 'Baseline jar SHA-256 computation did not produce lowercase hex.' }

$operatingSystem = Get-CimInstance -ClassName Win32_OperatingSystem
$startedAtUtc = (Get-Date).ToUniversalTime().ToString('o')
$manifest = [ordered]@{
    schemaVersion   = 1
    runId           = $RunId
    batchId         = $BatchId
    purpose         = $Purpose
    repetition      = $Repetition
    profile         = 'capacity-test'
    protocol        = 'baseline-v1'
    workloadVersion = 'single-turn-closed-v4'
    matrixRow       = 'B0'
    users           = $Users
    seconds         = $Seconds
    port            = $Port
    startedAt       = $startedAtUtc
    completedAt     = $startedAtUtc
    git             = [ordered]@{ commit = $gitHead; dirty = -not $worktreeClean }
    sourceSha       = $sourceSha
    jarSha256       = $jarSha256
    machine         = [ordered]@{
        logicalProcessorCount    = [Environment]::ProcessorCount
        totalPhysicalMemoryBytes = [long]$operatingSystem.TotalVisibleMemorySize * 1024L
        osVersion                = [string]$operatingSystem.Version
    }
    config          = $baselineB0Config
    safety          = [ordered]@{ realProviderCredentialRead = $false }
    outcome         = [ordered]@{
        status            = 'running'
        exitCode          = $null
        evidenceValid     = $false
        performancePassed = $false
        windowTps         = $null
        cleanupVerified   = $false
    }
    artifacts       = @(
        'manifest.json', 'run.log', 'processes.json', 'baseline.json',
        'backend.out.log', 'backend.err.log', 'runner.out.log', 'runner.err.log',
        'injection.json', 'turn-ledger.jsonl', 'resources.json', 'pool.jsonl', 'evidence.json'
    )
}
Write-BaselineJsonFile -Path (Join-Path $runDirectory 'manifest.json') -Document $manifest
Add-BaselineRunLog "attempt start purpose=$Purpose repetition=$Repetition runId=$RunId sourceSha=$sourceSha jarSha256=$jarSha256"

$submitted = 0L
$successful = 0L
$performancePassed = $false
$windowTps = 0.0
$evidenceValid = $false
$cleanupVerified = $false
$backend = $null
$failure = $null
$exitCode = 0
try {
    Import-ChatAgentLocalEnvironment $paths.EnvironmentFile
    $env:SPRING_PROFILES_ACTIVE = 'capacity-test'
    $env:CHATAGENT_RATE_LIMIT_ENTRY_ENABLED = 'false'
    $env:CHATAGENT_RATE_LIMIT_AGENT_RUN_ENABLED = 'false'
    $env:CHATAGENT_MQ_CONSUMERS_AGENT_CONCURRENCY = [string]$baselineB0Config.agentConcurrency
    $env:CHATAGENT_MQ_CONSUMERS_AGENT_PREFETCH = [string]$baselineB0Config.agentPrefetch
    $env:SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE = [string]$baselineB0Config.hikariMaximumPoolSize
    $env:CHATAGENT_MQ_OUTBOX_POLL_INTERVAL_MS = [string]$baselineB0Config.outboxPollIntervalMs
    $env:CHATAGENT_MQ_OUTBOX_BATCH_SIZE = [string]$baselineB0Config.outboxBatchSize
    $env:CHATAGENT_CAPACITY_TEST_MOCK_TTFT_MS = [string]$baselineB0Config.mockTtftMs
    $env:CHATAGENT_CAPACITY_TEST_MOCK_STREAM_TOTAL_MS = [string]$baselineB0Config.mockStreamTotalMs
    $env:CHATAGENT_LOAD_CONCURRENT_USERS = [string]$Users
    $env:CHATAGENT_LOAD_HOLD_SECONDS = [string]$Seconds
    $env:CHATAGENT_E2E_AWAIT_SECONDS = '30'
    $env:CHATAGENT_LOAD_USER_PREFIX = $prefix
    $env:CHATAGENT_TURN_OUTCOME_PATH = Join-Path $runDirectory 'gatling-turn-outcomes.json'
    $env:CHATAGENT_TURN_SAMPLES_PATH = Join-Path $runDirectory 'turn-samples.json'

    Initialize-ChatAgentLoadStack | Out-Null
    Assert-ChatAgentLoadStackClean | Out-Null
    Add-BaselineRunLog 'load stack isolated and verified clean'

    # Set after the environment import so no inherited key can win, and before the backend starts
    # so Start-Process passes them on to the JVM. Both spellings are set: the Spring relaxed
    # binding covers either, and the second guards against a non-relaxed lookup.
    $env:CAPACITY_EVIDENCE_DIR = $runDirectory
    $env:CAPACITY_EVIDENCEDIR = $runDirectory
    if ($env:CAPACITY_EVIDENCE_DIR -ne $runDirectory -or $env:CAPACITY_EVIDENCEDIR -ne $runDirectory) {
        throw 'Baseline evidence directory was not published to both CAPACITY_EVIDENCE_DIR environment names.'
    }
    Add-BaselineRunLog "capacity evidence dir set runId=$RunId"

    $backend = Start-ChatAgentTestBackend -JarPath $jar -MavenRoot $paths.MavenRoot `
        -RunDirectory $runDirectory -Port $Port -LogPrefix 'backend'
    Write-BaselineJsonFile -Depth 5 -Path (Join-Path $runDirectory 'processes.json') `
        -Document @{ schemaVersion = 1; ownedPids = @($backend.Id); cleanupVerified = $false }
    Wait-BaselineBackendReady -Backend $backend -Port $Port `
        -LogPath (Join-Path $runDirectory 'backend.out.log') `
        -PoolPath (Join-Path $runDirectory 'pool.jsonl') `
        -TimeoutSeconds 180
    Add-BaselineRunLog 'backend healthy, configuration snapshot emitted and pool sampler writing within 180 second deadline'

    $intendedConfig = @{}
    foreach ($key in $baselineB0Config.Keys) { $intendedConfig[$key] = $baselineB0Config[$key] }
    $intendedConfig['profile'] = 'capacity-test'
    $snapshot = Get-ChatAgentCapacityConfigFromLog (Join-Path $runDirectory 'backend.out.log')
    $mismatches = @(Test-ChatAgentCapacityConfigSnapshot -Actual $snapshot -Intended $intendedConfig -Fields @($intendedConfig.Keys))
    if ($mismatches.Count -gt 0) {
        throw ('Backend effective configuration does not match the fixed B0 baseline protocol: ' + ($mismatches -join '; '))
    }
    if ($env:CAPACITY_EVIDENCE_DIR -ne $runDirectory) {
        throw 'Backend process evidence-dir setting drifted from the isolated run directory.'
    }
    if ((Get-ChatAgentRedisCardinality) -ne 0) { throw 'Redis permit set was not empty before the baseline attempt.' }
    Add-BaselineRunLog 'effective configuration snapshot validated against the fixed B0 protocol'

    $driverResult = Invoke-BaselineDriver -RunDir $runDirectory -Prefix $prefix -Port $Port `
        -Users $Users -Seconds $Seconds -Purpose $Purpose -Backend $backend
    if (-not $driverResult -or $null -eq $driverResult.PSObject.Properties['KoPercent']) {
        throw 'Invoke-BaselineDriver did not return an object carrying KoPercent.'
    }
    $koPercent = [double]$driverResult.KoPercent
    if ([double]::IsNaN($koPercent) -or [double]::IsInfinity($koPercent) -or $koPercent -lt 0 -or $koPercent -gt 100) {
        throw "Baseline driver returned an invalid KoPercent: $koPercent"
    }
    Add-BaselineRunLog "driver completed koPercent=$koPercent"

    $settlement = Complete-BaselineEvidence -RunDir $runDirectory -Prefix $prefix -Users $Users `
        -Seconds $Seconds -Purpose $Purpose -Port $Port -KoPercent $koPercent
    foreach ($field in @('submitted', 'successful', 'performancePassed', 'windowTps')) {
        if ($null -eq $settlement -or $null -eq $settlement.PSObject.Properties[$field] -or $null -eq $settlement.$field) {
            throw "Complete-BaselineEvidence returned incomplete statistics: '$field' is missing."
        }
    }
    $submitted = [long]$settlement.submitted
    $successful = [long]$settlement.successful
    $performancePassed = [bool]$settlement.performancePassed
    $windowTps = [double]$settlement.windowTps
    if ([double]::IsNaN($windowTps) -or [double]::IsInfinity($windowTps) -or $windowTps -lt 0) {
        throw "Complete-BaselineEvidence returned an invalid windowTps: $windowTps"
    }
    if ($submitted -lt 0 -or $successful -lt 0 -or $successful -gt $submitted) {
        throw "Complete-BaselineEvidence returned contradictory counts: submitted=$submitted successful=$successful"
    }

    $missingEvidence = @(Get-ChildItem -LiteralPath $runDirectory -File | ForEach-Object { $_.Name })
    $requiredEvidence = @('evidence.json', 'injection.json', 'pool.jsonl', 'resources.json', 'run.log', 'turn-ledger.jsonl')
    $absentEvidence = @($requiredEvidence | Where-Object { $missingEvidence -notcontains $_ })
    if ($absentEvidence.Count -gt 0) {
        throw ('Baseline evidence files are missing after settlement: ' + ($absentEvidence -join ', '))
    }
    if ((Get-Item -LiteralPath (Join-Path $runDirectory 'pool.jsonl')).Length -le 0) {
        throw 'pool.jsonl exists but contains no sampler records.'
    }
    $evidenceValid = $true
    Add-BaselineRunLog "settlement completed submitted=$submitted successful=$successful performancePassed=$performancePassed windowTps=$windowTps"
} catch {
    $failure = $_
    $exitCode = 1
    Add-BaselineRunLog ('failureType=' + (Get-BaselineSafeText $_.Exception.GetType().Name))
    Add-BaselineRunLog ('failureId=' + (Get-BaselineSafeText $_.FullyQualifiedErrorId))
    Add-BaselineRunLog ('failureLocation=' + (Get-BaselineSafeText $_.InvocationInfo.ScriptLineNumber))
    Add-BaselineRunLog ('failureMessage=' + (Get-BaselineSafeText $_.Exception.Message))
} finally {
    Stop-ChatAgentOwnedProcesses @($backend)
    $remainingUsers = -1
    if ($backend) {
        try {
            Remove-ChatAgentTestUsersByPrefix $prefix
            $remainingUsers = [long](Invoke-ChatAgentSqlScalar "SELECT COUNT(*) FROM t_user WHERE deleted = FALSE AND username LIKE '$prefix-%';")
        } catch {
            Add-BaselineRunLog ('cleanupFailure=' + (Get-BaselineSafeText $_.Exception.Message))
            if (-not $failure) { $failure = $_; $exitCode = 1 }
        }
    }
    $portFree = -not [bool](Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)
    $cleanupVerified = $portFree -and $remainingUsers -eq 0
    Write-BaselineJsonFile -Depth 5 -Path (Join-Path $runDirectory 'processes.json') `
        -Document @{ schemaVersion = 1; ownedPids = @(); cleanupVerified = $cleanupVerified }
    Add-BaselineRunLog "cleanup verified=$cleanupVerified portFree=$portFree remainingUsers=$remainingUsers"

    # The v4 summary mirrors the BP-06 publication schema exactly; failed attempts keep the field
    # surface so the denominator and diagnostics survive instead of being deleted.
    $baselineDocument = [ordered]@{
        schemaVersion     = 4
        batchId           = $BatchId
        runId             = $RunId
        repetition        = $Repetition
        purpose           = $Purpose
        sourceSha         = if ($sourceSha) { $sourceSha } else { '' }
        jarSha256         = if ($jarSha256) { $jarSha256 } else { '' }
        users             = $Users
        seconds           = $Seconds
        cleanupVerified   = $cleanupVerified
        exitCode          = $exitCode
        evidenceValid     = $evidenceValid
        performancePassed = $performancePassed
        windowTps         = $windowTps
        submitted         = $submitted
        successful        = $successful
        config            = $baselineB0Config
    }
    Write-BaselineJsonFile -Depth 6 -Path (Join-Path $runDirectory 'baseline.json') -Document $baselineDocument

    $manifest.outcome.status = if ($exitCode -eq 0) { 'completed' } else { 'failed' }
    $manifest.outcome.exitCode = $exitCode
    $manifest.outcome.evidenceValid = $evidenceValid
    $manifest.outcome.performancePassed = $performancePassed
    $manifest.outcome.windowTps = $windowTps
    $manifest.outcome.cleanupVerified = $cleanupVerified
    $manifest.completedAt = (Get-Date).ToUniversalTime().ToString('o')
    Write-BaselineJsonFile -Depth 8 -Path (Join-Path $runDirectory 'manifest.json') -Document $manifest
    Add-BaselineRunLog "attempt end exitCode=$exitCode evidenceValid=$evidenceValid cleanupVerified=$cleanupVerified"
}
if ($failure) { Add-BaselineRunLog 'runner exiting with failure status' }
exit $exitCode
