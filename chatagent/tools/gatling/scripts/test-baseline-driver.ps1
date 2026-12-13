# BP-D07 driver contract. Offline only: it proves path/prefix gating, the Gatling
# argument and exit-code command shape, the failure gates on a missing, non-integer or
# non-zero Gatling outcome, the elapsed-time compensated one-second drain cadence, the
# owned process-tree kill, and the full driver flow (success, wall timeout, non-zero
# exit, stalled drain, independent clean assertion) against a fake Maven wrapper with a
# faked resource sampler. No backend, services, Maven, network or secrets are touched;
# the only spawned processes are short-lived local cmd/powershell tree-kill probes.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'baseline-driver.ps1')

$pass = 0
$failures = [System.Collections.Generic.List[string]]::new()
$testRoot = Join-Path $env:TEMP ('chatagent-baseline-driver-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force -Path $testRoot | Out-Null

function Assert-True([string]$Name, $Condition) {
    if ($Condition) { $script:pass++ } else { $script:failures.Add("expected pass: $Name") }
}

function Assert-Equal([string]$Name, $Expected, $Actual) {
    if ($Expected -eq $Actual) { $script:pass++ } else { $script:failures.Add("$Name expected '$Expected' got '$Actual'") }
}

function Assert-Throws([string]$Name, [scriptblock]$Body) {
    $threw = $false
    try { & $Body | Out-Null } catch { $script:lastThrowMessage = $_.Exception.Message; $threw = $true }
    if ($threw) { $script:pass++ } else { $script:failures.Add("expected abort: $Name") }
}

function New-BaselineSample {
    param([long]$Ready = 0, [long]$Unacknowledged = 0, [long]$Permits = 0, [long]$PendingOutbox = 0)
    [pscustomobject]@{
        timestampMs = [long]([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())
        ready = $Ready; unacknowledged = $Unacknowledged; permits = $Permits; pendingOutbox = $PendingOutbox
    }
}

function New-FakeRunDir {
    param([string]$ExitCode, [string[]]$ReportLines)
    $dir = Join-Path $testRoot ([guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    if ($null -ne $ExitCode) {
        Set-Content -LiteralPath (Join-Path $dir 'gatling-exit-code.txt') -Value $ExitCode -Encoding ascii
    }
    if ($null -ne $ReportLines) {
        Set-Content -LiteralPath (Join-Path $dir 'gatling.out.log') -Value $ReportLines -Encoding ascii
    }
    return $dir
}

try {
    # BP07-D07-A run contract gating: absolute paths, generated prefix, workload shape
    $valid = Join-Path $testRoot 'run-valid'
    New-Item -ItemType Directory -Force -Path $valid | Out-Null
    $prefix = 'capacity-' + ('a' * 12)
    $contract = Get-BaselineDriverContract -RunDir $valid -Prefix $prefix -Port 8080 `
        -Users 20 -Seconds 300 -Purpose 'Formal'
    Assert-Equal 'contract run directory is absolute' $valid $contract.RunDir
    Assert-Equal 'contract prefix is kept' $prefix $contract.Prefix
    Assert-True 'formal is not a smoke run' (-not $contract.Smoke)
    Assert-True 'smoke is flagged' (Get-BaselineDriverContract -RunDir $valid -Prefix $prefix -Port 8080 `
        -Users 1 -Seconds 1 -Purpose 'Smoke').Smoke

    Assert-Throws 'relative run directory aborts' {
        Get-BaselineDriverContract -RunDir 'artifacts\run' -Prefix $prefix -Port 8080 -Users 5 -Seconds 60 -Purpose 'Preflight'
    }
    Assert-Throws 'missing run directory aborts' {
        Get-BaselineDriverContract -RunDir (Join-Path $testRoot 'absent') -Prefix $prefix -Port 8080 -Users 5 -Seconds 60 -Purpose 'Preflight'
    }
    Assert-Throws 'foreign user prefix aborts' {
        Get-BaselineDriverContract -RunDir $valid -Prefix 'other-prefix-xyz' -Port 8080 -Users 5 -Seconds 60 -Purpose 'Preflight'
    }
    Assert-Throws 'uppercase hex user prefix aborts' {
        Get-BaselineDriverContract -RunDir $valid -Prefix ('capacity-' + ('A' * 12)) -Port 8080 -Users 5 -Seconds 60 -Purpose 'Preflight'
    }
    Assert-Throws 'non-positive user width aborts' {
        Get-BaselineDriverContract -RunDir $valid -Prefix $prefix -Port 8080 -Users 0 -Seconds 60 -Purpose 'Preflight'
    }
    Assert-Throws 'non-positive window aborts' {
        Get-BaselineDriverContract -RunDir $valid -Prefix $prefix -Port 8080 -Users 5 -Seconds 0 -Purpose 'Preflight'
    }
    Assert-Throws 'smoke with a wider workload aborts' {
        Get-BaselineDriverContract -RunDir $valid -Prefix $prefix -Port 8080 -Users 2 -Seconds 60 -Purpose 'Smoke'
    }

    # The evidence seam the Java ledger requires: absolute directory, run prefix on
    # both userPrefix and capacityRunId, so the child can never inject foreign users.
    $arguments = @(New-BaselineGatlingArgumentList -Contract $contract -MavenRoot 'C:\fake\chatagent')
    Assert-True 'simulation class is fixed' (
        @($arguments | Where-Object { $_ -eq "-Dgatling.simulationClass=$BaselineSimulationClass" }).Count -eq 1)
    Assert-True 'loopback port is the owned backend' (
        @($arguments | Where-Object { $_ -eq '-DbaseUrl=http://localhost:8080' }).Count -eq 1)
    Assert-True 'capacityRunId equals the prefix' (
        @($arguments | Where-Object { $_ -eq "-DcapacityRunId=$prefix" }).Count -eq 1)
    Assert-True 'userPrefix equals the run prefix' (
        @($arguments | Where-Object { $_ -eq "-DuserPrefix=$prefix" }).Count -eq 1)
    Assert-True 'evidence directory is the absolute run directory' (
        @($arguments | Where-Object { $_ -eq "-DcapacityEvidenceDir=$valid" }).Count -eq 1)
    Assert-True 'workload width and window travel to the simulation' (
        (@($arguments | Where-Object { $_ -eq '-DconcurrentUsers=20' }).Count -eq 1) -and
        (@($arguments | Where-Object { $_ -eq '-DholdSeconds=300' }).Count -eq 1))
    Assert-True 'turn await bound is stated' (
        @($arguments | Where-Object { $_ -eq '-De2eAwaitSeconds=30' }).Count -eq 1)
    Assert-True 'formal run has no smoke flag' (
        @($arguments | Where-Object { $_ -eq '-DcapacitySmoke=true' }).Count -eq 0)
    $smokeContract = Get-BaselineDriverContract -RunDir $valid -Prefix $prefix -Port 8080 `
        -Users 1 -Seconds 1 -Purpose 'Smoke'
    Assert-True 'smoke run passes the single-turn flag' (
        @(New-BaselineGatlingArgumentList -Contract $smokeContract -MavenRoot 'C:\fake\chatagent' |
            Where-Object { $_ -eq '-DcapacitySmoke=true' }).Count -eq 1)
    Assert-Throws 'relative maven root aborts argument build' {
        New-BaselineGatlingArgumentList -Contract $contract -MavenRoot 'chatagent'
    }

    # Child command records the exit code inside the run directory
    $fakeMaven = Join-Path $testRoot 'fake-maven'
    New-Item -ItemType Directory -Force -Path $fakeMaven | Out-Null
    Set-Content -LiteralPath (Join-Path $fakeMaven 'mvnw.cmd') -Value '@exit 0' -Encoding ascii
    $command = New-BaselineGatlingCommand -Contract $contract -MavenRoot $fakeMaven `
        -ExitCodePath (Join-Path $valid 'gatling-exit-code.txt')
    Assert-True 'command records the exit code' ($command -match 'gatling-exit-code\.txt')
    Assert-True 'command invokes the wrapper' ($command -match 'mvnw\.cmd')
    Assert-Throws 'missing maven wrapper aborts before launch' {
        New-BaselineGatlingCommand -Contract $contract -MavenRoot (Join-Path $testRoot 'no-maven-here') `
            -ExitCodePath (Join-Path $valid 'gatling-exit-code.txt')
    }
    Assert-Throws 'driver aborts before touching the stack on a bad run directory' {
        Invoke-BaselineDriver -RunDir 'artifacts\run' -Prefix $prefix -Port 8080 -Users 20 -Seconds 300 `
            -Purpose 'Formal' -Backend ([System.Diagnostics.Process]::GetCurrentProcess())
    }
    Assert-Throws 'non-positive wall slack aborts before launch' {
        Invoke-BaselineDriver -RunDir $valid -Prefix $prefix -Port 8080 -Users 1 -Seconds 1 `
            -Purpose 'Smoke' -Backend ([System.Diagnostics.Process]::GetCurrentProcess()) -WallSlackSeconds 0
    }
    Assert-Throws 'non-positive drain deadline aborts before launch' {
        Invoke-BaselineDriver -RunDir $valid -Prefix $prefix -Port 8080 -Users 1 -Seconds 1 `
            -Purpose 'Smoke' -Backend ([System.Diagnostics.Process]::GetCurrentProcess()) `
            -WallSlackSeconds 120 -DrainDeadlineSeconds 0
    }

    # Gatling outcome gates: missing, corrupt, non-zero and parsed KO percent
    $okDir = New-FakeRunDir -ExitCode '0' -ReportLines @(
        '> request count                         | 200   |',
        '> KO                                     2')
    $outcome = Get-BaselineGatlingOutcome -RunDir $okDir
    Assert-Equal 'zero exit code is reported' 0 $outcome.ExitCode
    Assert-Equal 'KO percent is one percent of requests' 1.0 $outcome.KoPercent

    Assert-Throws 'missing exit code file aborts' {
        Get-BaselineGatlingOutcome -RunDir (New-FakeRunDir -ExitCode $null -ReportLines @('> KO 0'))
    }
    Assert-Throws 'non-integer exit code aborts' {
        Get-BaselineGatlingOutcome -RunDir (New-FakeRunDir -ExitCode 'abc' -ReportLines @('> KO 0'))
    }
    Assert-Throws 'unparseable Gatling report aborts' {
        Get-BaselineGatlingOutcome -RunDir (New-FakeRunDir -ExitCode '0' -ReportLines @('nothing here'))
    }
    $failed = Get-BaselineGatlingOutcome -RunDir (New-FakeRunDir -ExitCode '1' -ReportLines @(
        '> request count                         | 10    |', '> KO                                     5'))
    Assert-Equal 'failed run exit code is preserved' 1 $failed.ExitCode
    Assert-Equal 'failed run KO percent is preserved' 50.0 $failed.KoPercent

    # BP07-D07-B bounded drain: one 60 s window, three consecutive zero observations,
    # elapsed-time compensated one-second ticks (no sleep-after-cost drift).
    # Monotonic sequence clock: 20 ms test ticks cannot prove timestamp distinctness
    # through UtcNow, whose Windows resolution (~15.6 ms) may collapse two samples.
    # $script: is required: a plain increment inside the invoked scriptblock would write
    # a per-invocation local copy and every sample would carry the same timestamp.
    $samples = [System.Collections.Generic.List[object]]::new()
    $script:drainSequenceTick = 0
    $drained = Wait-BaselineDrain -Sampler {
        $script:drainSequenceTick++
        [pscustomobject]@{ timestampMs = [long](1700000000000L + $script:drainSequenceTick); ready = 0L; unacknowledged = 0L; permits = 0L; pendingOutbox = 0L }
    } -Samples $samples -DeadlineSeconds 2 -SampleMs 20
    Assert-True 'clean drain reports success' $drained
    Assert-True 'drain samples are recorded inline' ($samples.Count -ge $BaselineDrainZeroSamples)
    $tail = @($samples[-3..-1])
    Assert-True 'drain tail has three distinct timestamps' (
        @($tail | ForEach-Object { $_.timestampMs } | Select-Object -Unique).Count -eq 3)

    # A sampler costing 20 ms per tick under a 50 ms step: naive sleep-after-sample
    # would cap at ~14 samples in one second; elapsed compensation keeps ~20.
    $driftSamples = [System.Collections.Generic.List[object]]::new()
    $driftDrained = Wait-BaselineDrain -Sampler {
        Start-Sleep -Milliseconds 20
        New-BaselineSample -Ready 1
    } -Samples $driftSamples -DeadlineSeconds 1 -SampleMs 50
    Assert-True 'non-zero queues never drain' (-not $driftDrained)
    Assert-True 'drain cadence is elapsed-time compensated, not drifting with sample cost' (
        $driftSamples.Count -ge 16)

    $stalled = [System.Collections.Generic.List[object]]::new()
    $stalledDrained = Wait-BaselineDrain -Sampler { New-BaselineSample -Ready 1 } -Samples $stalled `
        -DeadlineSeconds 1 -SampleMs 20
    Assert-True 'stalled drain reports failure' (-not $stalledDrained)
    Assert-True 'stalled drain still keeps its samples' ($stalled.Count -ge 1)

    Assert-Throws 'a failed observation aborts the drain instead of reading zero' {
        Wait-BaselineDrain -Sampler { throw 'observation failed' } -Samples ([System.Collections.Generic.List[object]]::new()) `
            -DeadlineSeconds 1 -SampleMs 20
    }
    Assert-Throws 'a malformed drain sample aborts' {
        $bad = [System.Collections.Generic.List[object]]::new()
        Wait-BaselineDrain -Sampler { [pscustomobject]@{ ready = 0 } } -Samples $bad `
            -DeadlineSeconds 1 -SampleMs 20
    }
    Assert-Throws 'non-positive drain bounds abort' {
        Wait-BaselineDrain -Sampler { New-BaselineSample } -Samples $samples -DeadlineSeconds 0
    }
    Assert-Throws 'zero drain sample step aborts' {
        Wait-BaselineDrain -Sampler { New-BaselineSample } -Samples $samples -DeadlineSeconds 1 -SampleMs 0
    }

    # The driver samples through a closure that captures the owned backend process, so
    # prove a captured local reaches the sampler instead of resolving to null.
    $capturedValue = 7
    $capturingSampler = { New-BaselineSample -Ready $capturedValue }.GetNewClosure()
    $closureSamples = [System.Collections.Generic.List[object]]::new()
    $null = Wait-BaselineDrain -Sampler $capturingSampler -Samples $closureSamples `
        -DeadlineSeconds 1 -SampleMs 20
    Assert-True 'closure sampler sees the captured value' ($closureSamples[0].ready -eq 7)

    # Resource evidence: the validator reads a top-level sample array and needs the tail
    $shortSamples = [System.Collections.Generic.List[object]]::new()
    Assert-Throws 'too few samples cannot prove the run' {
        Write-BaselineResourceEvidence -RunDir $valid -Samples $shortSamples
    }
    $seriesSamples = [System.Collections.Generic.List[object]]::new()
    foreach ($ready in @(5, 2, 0, 0, 0)) { $seriesSamples.Add((New-BaselineSample -Ready $ready)) }
    Write-BaselineResourceEvidence -RunDir $valid -Samples $seriesSamples
    # PS 5.1 hands a parsed JSON array to the pipeline as one Object[], so unwrap by
    # assignment instead of piping into @().
    $parsedResources = Get-Content -Raw -LiteralPath (Join-Path $valid 'resources.json') | ConvertFrom-Json
    $written = @($parsedResources)
    Assert-Equal 'resources.json is a flat sample array' 5 $written.Count
    Assert-Equal 'resources.json keeps the tail drain reading' 0 ([long]$written[-1].ready)

    # BP07-D07-C owned process tree: the driver must reach the mvnw/cmd/java descendants
    # that a wrapper-only Stop-Process leaves behind.
    $selfTree = @(Get-BaselineProcessTree -ProcessId ([System.Diagnostics.Process]::GetCurrentProcess().Id))
    Assert-True 'own process tree contains this pid' (
        $selfTree -contains [System.Diagnostics.Process]::GetCurrentProcess().Id)

    $probe = Start-Process -FilePath 'cmd.exe' `
        -ArgumentList @('/c', 'powershell -NoProfile -Command "Start-Sleep -Seconds 60"') `
        -WindowStyle Hidden -PassThru
    $probeTree = @()
    for ($attempt = 1; $attempt -le 40; $attempt++) {
        $probeTree = @(Get-BaselineProcessTree -ProcessId $probe.Id)
        if ($probeTree.Count -ge 2) { break }
        Start-Sleep -Milliseconds 250
    }
    Assert-True 'wrapper probe exposes its owned descendant' ($probeTree.Count -ge 2)
    $probeIds = @($probeTree | Where-Object { $_ -ne $probe.Id })
    Stop-BaselineProcessTree -ProcessId $probe.Id | Out-Null
    $probeResidue = Wait-BaselineProcessTreeGone -ProcessIds $probeTree -Attempts 20 -DelayMs 250
    Assert-True 'tree kill leaves no owned descendant alive' ($probeResidue -eq 0)

    # BP07-D07-D full driver flow against a fake Maven wrapper (offline observations).
    # Fakes replace only this test scope's observation seam; the driver under test is real.
    $script:fakeSampleIndex = 0
    $script:cleanAssertionCalls = 0
    function Get-ChatAgentPaths {
        [pscustomobject]@{
            MavenRoot = $script:fakeFlowMavenRoot
            WorkspaceRoot = $testRoot
            EnvironmentFile = (Join-Path $testRoot 'unused-env.txt')
        }
    }
    function Get-BaselineResourceSample {
        param([System.Diagnostics.Process]$Backend)
        $script:fakeSampleIndex++
        [pscustomobject]@{
            timestampMs = [long](1700000000000L + $script:fakeSampleIndex)
            ready = [long]$script:fakeFlowReady
            unacknowledged = 0L; permits = 0L; pendingOutbox = 0L
            backendCpuMs = 1.0; logicalProcessors = 4L
            backendWorkingSetBytes = 1024L; availableMemoryBytes = 2048L
        }
    }
    function Assert-ChatAgentLoadStackClean { $script:cleanAssertionCalls++; $true }
    $script:fakeFlowReady = 0
    $currentProcess = [System.Diagnostics.Process]::GetCurrentProcess()

    # Success path: stale exit file is replaced, real report lines are parsed through
    # the wrapper redirection, the drain tail is all-zero, and the clean assertion runs.
    $script:fakeFlowMavenRoot = Join-Path $testRoot 'flow-maven-ok'
    New-Item -ItemType Directory -Force -Path $script:fakeFlowMavenRoot | Out-Null
    @(
        '@echo off',
        'echo ^> request count                         ^| 100   ^|',
        'echo ^> KO                                     3',
        'exit /b 0'
    ) | Set-Content -LiteralPath (Join-Path $script:fakeFlowMavenRoot 'mvnw.cmd') -Encoding ascii
    $okRun = New-FakeRunDir -ExitCode '99' -ReportLines $null
    $okResult = Invoke-BaselineDriver -RunDir $okRun -Prefix $prefix -Port 8080 -Users 1 -Seconds 1 `
        -Purpose 'Smoke' -Backend $currentProcess -WallSlackSeconds 60 -DrainDeadlineSeconds 10
    Assert-Equal 'flow exit code file is rewritten from the fresh child' '0' `
        ((Get-Content -Raw -LiteralPath (Join-Path $okRun 'gatling-exit-code.txt')).Trim())
    Assert-Equal 'flow KoPercent comes from the captured real report' 3.0 $okResult.KoPercent
    Assert-True 'flow drain reports success' $okResult.Drained
    $flowLog = Get-Content -Raw -LiteralPath (Join-Path $okRun 'run.log')
    Assert-True 'flow logs the wall deadline' ($flowLog -match 'gatlingWallTimeoutMs=61000')
    Assert-True 'flow logs the exit code and KO' (($flowLog -match 'gatlingExitCode=0') -and ($flowLog -match 'gatlingKoPercent=3'))
    Assert-True 'flow logs the drained marker' ($flowLog -match 'baselineDrained=True')
    Assert-True 'flow logs the independent clean verification' ($flowLog -match 'baselineStackCleanVerified=True')
    Assert-Equal 'independent clean assertion ran exactly once' 1 $script:cleanAssertionCalls
    $flowResources = @((Get-Content -Raw -LiteralPath (Join-Path $okRun 'resources.json') | ConvertFrom-Json))
    Assert-True 'flow resources.json has the drain tail' ($flowResources.Count -ge 3)
    Assert-True 'flow drain tail samples are distinct and zero' (
        (@($flowResources[-3..-1] | ForEach-Object { $_.timestampMs } | Select-Object -Unique).Count -eq 3) -and
        (@($flowResources[-3..-1] | Where-Object { $_.ready -ne 0 }).Count -eq 0))
    Assert-True 'flow clears its environment' (
        -not (Test-Path Env:CHATAGENT_LOAD_USER_PREFIX) -and -not (Test-Path Env:CHATAGENT_TURN_OUTCOME_PATH))

    # Wall timeout: the fake wrapper outlives hold + slack; the driver kills its tree
    # and fails with the timeout message instead of waiting forever.
    $script:fakeFlowMavenRoot = Join-Path $testRoot 'flow-maven-hang'
    New-Item -ItemType Directory -Force -Path $script:fakeFlowMavenRoot | Out-Null
    @(
        '@echo off',
        'waitfor NOEVENT /t 30 >nul',
        'exit /b 0'
    ) | Set-Content -LiteralPath (Join-Path $script:fakeFlowMavenRoot 'mvnw.cmd') -Encoding ascii
    $hangRun = New-FakeRunDir -ExitCode $null -ReportLines $null
    Assert-Throws 'wall timeout aborts the run' {
        Invoke-BaselineDriver -RunDir $hangRun -Prefix $prefix -Port 8080 -Users 1 -Seconds 1 `
            -Purpose 'Smoke' -Backend $currentProcess -WallSlackSeconds 1 -DrainDeadlineSeconds 1
    }
    Assert-True 'wall timeout message names the deadline' (
        $script:lastThrowMessage -match 'wall-clock deadline of 1 s hold \+ 1 s slack')
    $hangLog = Get-Content -Raw -LiteralPath (Join-Path $hangRun 'run.log')
    Assert-True 'wall timeout logs zero residue' ($hangLog -match 'gatlingWallTimedOut=1 residuePids=0')
    Assert-True 'wall timeout leaves no exit code claim' (
        -not (Test-Path -LiteralPath (Join-Path $hangRun 'gatling-exit-code.txt')))

    # Non-zero exit: the recorded child code, not the Maven redirection, fails the run,
    # and the parsed KO rides along in the failure message.
    $script:fakeFlowMavenRoot = Join-Path $testRoot 'flow-maven-fail'
    New-Item -ItemType Directory -Force -Path $script:fakeFlowMavenRoot | Out-Null
    @(
        '@echo off',
        'echo ^> request count                         ^| 10   ^|',
        'echo ^> KO                                     5',
        'exit /b 3'
    ) | Set-Content -LiteralPath (Join-Path $script:fakeFlowMavenRoot 'mvnw.cmd') -Encoding ascii
    $failRun = New-FakeRunDir -ExitCode $null -ReportLines $null
    Assert-Throws 'non-zero gatling exit aborts the run' {
        Invoke-BaselineDriver -RunDir $failRun -Prefix $prefix -Port 8080 -Users 1 -Seconds 1 `
            -Purpose 'Smoke' -Backend $currentProcess -WallSlackSeconds 60 -DrainDeadlineSeconds 10
    }
    Assert-True 'failure message preserves exit code and real KO' (
        $script:lastThrowMessage -match 'exit code 3' -and $script:lastThrowMessage -match 'KO 50%')

    # Stalled drain: a non-zero observation after a green Gatling run still fails and
    # keeps the evidence the settlement validator needs.
    $script:fakeFlowMavenRoot = Join-Path $testRoot 'flow-maven-stall'
    New-Item -ItemType Directory -Force -Path $script:fakeFlowMavenRoot | Out-Null
    @(
        '@echo off',
        'echo ^> request count                         ^| 10   ^|',
        'echo ^> KO                                     0',
        'exit /b 0'
    ) | Set-Content -LiteralPath (Join-Path $script:fakeFlowMavenRoot 'mvnw.cmd') -Encoding ascii
    $script:fakeFlowReady = 4
    $stallRun = New-FakeRunDir -ExitCode $null -ReportLines $null
    Assert-Throws 'stalled stack fails the run after Gatling exits' {
        Invoke-BaselineDriver -RunDir $stallRun -Prefix $prefix -Port 8080 -Users 1 -Seconds 1 `
            -Purpose 'Smoke' -Backend $currentProcess -WallSlackSeconds 60 -DrainDeadlineSeconds 2
    }
    Assert-True 'stalled drain keeps its samples in evidence' (
        (Get-Content -Raw -LiteralPath (Join-Path $stallRun 'resources.json') | ConvertFrom-Json).Count -ge 3)
    Assert-True 'stalled drain logs the failure marker' (
        (Get-Content -Raw -LiteralPath (Join-Path $stallRun 'run.log')) -match 'baselineDrained=False')
    Assert-Equal 'stalled drain never claims the stack is clean' 1 $script:cleanAssertionCalls
    $script:fakeFlowReady = 0
} finally {
    if ($probeIds) {
        foreach ($id in $probeIds) { Stop-Process -Id $id -Force -ErrorAction SilentlyContinue }
    }
    Remove-Item -LiteralPath $testRoot -Recurse -Force -ErrorAction SilentlyContinue
}

foreach ($failure in $failures) { Write-Output ('FAIL ' + $failure) }
Write-Output ('BP-D07 driver checks passed: ' + $pass + ', failed: ' + $failures.Count)
if ($failures.Count -gt 0) { throw 'Baseline driver checks failed.' }
