# BP-06 / BP-D07 baseline injection driver (P1-B). Dot-source only.
# Invoke-BaselineDriver runs after the caller has a healthy owned backend: it starts
# ChatTurnCapacitySimulation against the isolated stack, samples on elapsed-time
# compensated one-second ticks inline (never in a background job, so this process
# keeps the load-stack isolation state), enforces a wall-clock deadline of
# hold + 120 s (killing the owned child and its whole process tree on expiry), drains
# for at most 60 s after Gatling exits (the simulation already awaited each turn),
# and closes with an independent Assert-ChatAgentLoadStackClean after three
# consecutive zero observations. Reconciliation, publication and cleanup of the
# backend belong to baseline-settlement.ps1 and the matrix entry.
# Windows PowerShell 5.1; every path is absolute.

. (Join-Path $PSScriptRoot 'limiter-run-support.ps1')
. (Join-Path $PSScriptRoot 'baseline-monitor.ps1')

$BaselineSimulationClass = 'com.yulong.chatagent.load.ChatTurnCapacitySimulation'
$BaselineTurnAwaitSeconds = 30
$BaselineDrainSeconds = 60
$BaselineDrainZeroSamples = 3
$BaselineSampleIntervalMs = 1000
$BaselineGatlingWallSlackSeconds = 120
$BaselineUserPrefixPattern = '^capacity-[0-9a-f]{12}$'

function Get-BaselineDriverContract {
    param(
        [Parameter(Mandatory = $true)][string]$RunDir,
        [Parameter(Mandatory = $true)][string]$Prefix,
        [Parameter(Mandatory = $true)][int]$Port,
        [Parameter(Mandatory = $true)][int]$Users,
        [Parameter(Mandatory = $true)][int]$Seconds,
        [Parameter(Mandatory = $true)][ValidateSet('Smoke', 'Preflight', 'Formal')][string]$Purpose
    )
    if (-not [System.IO.Path]::IsPathRooted($RunDir)) {
        throw "Baseline driver needs an absolute run directory, got '$RunDir'."
    }
    $absoluteRunDir = [System.IO.Path]::GetFullPath($RunDir)
    if (-not (Test-Path -LiteralPath $absoluteRunDir -PathType Container)) {
        throw "Baseline driver run directory '$absoluteRunDir' does not exist."
    }
    if ($Prefix -cnotmatch $BaselineUserPrefixPattern) {
        throw "Baseline driver needs the generated run prefix (prefix=$BaselineUserPrefixPattern), got '$Prefix'."
    }
    if ($Port -lt 1 -or $Port -gt 65535) { throw "Baseline driver port '$Port' is out of range." }
    if ($Users -lt 1) { throw 'Baseline driver needs at least one closed user.' }
    if ($Seconds -lt 1) { throw 'Baseline driver needs a positive injection window in seconds.' }
    if ($Purpose -eq 'Smoke' -and $Users -ne 1) {
        throw 'Smoke is one virtual user for one turn; a wider smoke run is not a single-turn probe.'
    }
    [pscustomobject]@{
        RunDir  = $absoluteRunDir
        Prefix  = $Prefix
        Port    = $Port
        Users   = $Users
        Seconds = $Seconds
        Purpose = $Purpose
        Smoke   = ($Purpose -eq 'Smoke')
    }
}

function New-BaselineGatlingArgumentList {
    # The simulation reads its evidence contract from system properties, so the
    # run directory and capacityRunId must travel on the command line, absolute.
    param(
        [Parameter(Mandatory = $true)][pscustomobject]$Contract,
        [Parameter(Mandatory = $true)][string]$MavenRoot
    )
    if (-not [System.IO.Path]::IsPathRooted($MavenRoot)) {
        throw "Baseline driver needs an absolute Maven root, got '$MavenRoot'."
    }
    $arguments = @(
        '-q', '-f', 'tools\gatling\pom.xml', 'gatling:test',
        "-Dgatling.simulationClass=$BaselineSimulationClass",
        "-DbaseUrl=http://localhost:$($Contract.Port)",
        "-DconcurrentUsers=$($Contract.Users)",
        "-DholdSeconds=$($Contract.Seconds)",
        "-DuserPrefix=$($Contract.Prefix)",
        "-DcapacityEvidenceDir=$($Contract.RunDir)",
        "-DcapacityRunId=$($Contract.Prefix)",
        "-De2eAwaitSeconds=$BaselineTurnAwaitSeconds"
    )
    if ($Contract.Smoke) { $arguments += '-DcapacitySmoke=true' }
    return $arguments
}

function New-BaselineGatlingCommand {
    # The exit code is recorded inside the child so a torn-down parent session cannot
    # lose the only evidence that the simulation actually terminated.
    param(
        [Parameter(Mandatory = $true)][pscustomobject]$Contract,
        [Parameter(Mandatory = $true)][string]$MavenRoot,
        [Parameter(Mandatory = $true)][string]$ExitCodePath
    )
    if (-not (Test-Path -LiteralPath (Join-Path $MavenRoot 'mvnw.cmd') -PathType Leaf)) {
        throw "Baseline driver Maven wrapper '$MavenRoot\mvnw.cmd' is missing."
    }
    $maven = (Join-Path $MavenRoot 'mvnw.cmd').Replace("'", "''")
    $quoted = @(New-BaselineGatlingArgumentList -Contract $Contract -MavenRoot $MavenRoot |
        ForEach-Object { "'" + $_.Replace("'", "''") + "'" }) -join ' '
    return "& '$maven' $quoted; " +
        "`$code = `$LASTEXITCODE; Set-Content -LiteralPath '" + $ExitCodePath.Replace("'", "''") +
        "' -Value `$code; exit `$code"
}

function Get-BaselineGatlingOutcome {
    param([Parameter(Mandatory = $true)][string]$RunDir)
    $exitCodePath = Join-Path $RunDir 'gatling-exit-code.txt'
    if (-not (Test-Path -LiteralPath $exitCodePath -PathType Leaf)) {
        throw 'Baseline evidence is missing: the Gatling child recorded no exit code.'
    }
    $exitCodeText = (Get-Content -Raw -LiteralPath $exitCodePath).Trim()
    if ($exitCodeText -notmatch '^-?[0-9]+$') {
        throw "Baseline evidence is corrupt: Gatling exit code '$exitCodeText' is not an integer."
    }
    $exitCode = [int]$exitCodeText
    $koPercent = Get-GatlingGlobalKoPercent (Join-Path $RunDir 'gatling.out.log')
    [pscustomobject]@{ ExitCode = $exitCode; KoPercent = [double]$koPercent }
}

function Add-BaselineDrainSample {
    param(
        [Parameter(Mandatory = $true)] $Sample,
        [System.Collections.Generic.List[object]]$Samples
    )
    if ($null -eq $Samples) { throw 'Baseline drain sample list is missing.' }
    foreach ($field in @('ready', 'unacknowledged', 'permits', 'pendingOutbox')) {
        $property = $Sample.PSObject.Properties[$field]
        if ($null -eq $property -or $property.Value -isnot [long] -or [long]$property.Value -lt 0) {
            throw "Baseline drain observation field '$field' is missing or not a non-negative count."
        }
    }
    $Samples.Add($Sample)
    return ($Sample.ready -eq 0 -and $Sample.unacknowledged -eq 0 -and
            $Sample.permits -eq 0 -and $Sample.pendingOutbox -eq 0)
}

function Wait-BaselineDrain {
    # BP-05 / AC-05: the simulation already awaited every turn inside its own budget,
    # so after Gatling exits the drain is one bounded 60 s window waiting for the
    # queues, permits and pending Outbox to read zero on three consecutive one-second
    # samples. Ticks are aligned to elapsed time since drain start, so a slow
    # observation shortens the sleep instead of drifting the cadence; the resource
    # series keeps its one-second tail through the drain. A throwing observation
    # never counts as zero.
    param(
        [Parameter(Mandatory = $true)][scriptblock]$Sampler,
        [System.Collections.Generic.List[object]]$Samples,
        [int]$DeadlineSeconds = $BaselineDrainSeconds,
        [int]$SampleMs = $BaselineSampleIntervalMs
    )
    if ($null -eq $Samples) { throw 'Baseline drain sample list is missing.' }
    if ($DeadlineSeconds -lt 1 -or $SampleMs -lt 1) {
        throw 'Baseline drain bounds must be a positive deadline and a positive sample step.'
    }
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    $deadlineMs = [long]$DeadlineSeconds * 1000L
    $nextTickMs = 0L
    $consecutiveZero = 0
    while ($watch.ElapsedMilliseconds -lt $deadlineMs) {
        if (Add-BaselineDrainSample -Sample (& $Sampler) -Samples $Samples) { $consecutiveZero++ } else { $consecutiveZero = 0 }
        if ($consecutiveZero -ge $BaselineDrainZeroSamples) { return $true }
        $nextTickMs += $SampleMs
        $remainingMs = $nextTickMs - $watch.ElapsedMilliseconds
        if ($remainingMs -gt 0) { Start-Sleep -Milliseconds ([int]$remainingMs) }
    }
    return $false
}

function Write-BaselineResourceEvidence {
    param(
        [Parameter(Mandatory = $true)][string]$RunDir,
        [System.Collections.Generic.List[object]]$Samples
    )
    if ($Samples.Count -lt $BaselineDrainZeroSamples) {
        throw "Baseline evidence is missing: only $($Samples.Count) resource samples were collected."
    }
    # The resources validator reads a top-level JSON array of per-second samples.
    ConvertTo-Json -InputObject @($Samples.ToArray()) -Depth 4 -Compress |
        Set-Content -LiteralPath (Join-Path $RunDir 'resources.json') -Encoding UTF8
}

function Get-BaselineProcessTree {
    # Parent-first list of the owned child and all of its live descendants, so the
    # driver can see the mvnw/cmd/java chain that Start-Process alone cannot reach.
    param([Parameter(Mandatory = $true)][int]$ProcessId)
    $ids = [System.Collections.Generic.List[int]]::new()
    $pending = [System.Collections.Generic.Queue[int]]::new()
    $pending.Enqueue($ProcessId)
    while ($pending.Count -gt 0) {
        $current = $pending.Dequeue()
        $ids.Add($current)
        $children = @(Get-CimInstance -ClassName Win32_Process -Filter "ParentProcessId = $current" `
            -ErrorAction SilentlyContinue | ForEach-Object { [int]$_.ProcessId })
        foreach ($child in $children) { $pending.Enqueue($child) }
    }
    return $ids
}

function Stop-BaselineProcessTree {
    # Parent-first, then re-scan: killing a child first lets its parent continue the
    # batch script (exit /b, Set-Content) and forge the outcome the kill is meant to
    # prove. Dead parents still own their children in Win32_Process, so re-querying
    # the original root sweeps anything the previous pass revived.
    param([Parameter(Mandatory = $true)][int]$ProcessId)
    $seen = [System.Collections.Generic.HashSet[int]]::new()
    for ($pass = 1; $pass -le 5; $pass++) {
        $fresh = @(Get-BaselineProcessTree -ProcessId $ProcessId |
            Where-Object { -not $seen.Contains($_) })
        if ($fresh.Count -eq 0) { break }
        foreach ($id in $fresh) {
            $null = $seen.Add($id)
            Stop-Process -Id $id -Force -ErrorAction SilentlyContinue
        }
        Start-Sleep -Milliseconds 200
    }
    return @($seen)
}

function Wait-BaselineProcessTreeGone {
    # Bounded post-kill reconciliation: returns the count of tree members still alive
    # after at most 5 s. Never throws; the caller records the residue in run.log.
    param(
        [int[]]$ProcessIds,
        [int]$Attempts = 10,
        [int]$DelayMs = 500
    )
    $alive = @($ProcessIds)
    for ($attempt = 1; $attempt -le $Attempts -and $alive.Count -gt 0; $attempt++) {
        Start-Sleep -Milliseconds $DelayMs
        $alive = @($alive | Where-Object { Get-Process -Id $_ -ErrorAction SilentlyContinue })
    }
    return @($alive).Count
}

function Invoke-BaselineDriver {
    param(
        [Parameter(Mandatory = $true)][string]$RunDir,
        [Parameter(Mandatory = $true)][string]$Prefix,
        [Parameter(Mandatory = $true)][int]$Port,
        [Parameter(Mandatory = $true)][int]$Users,
        [Parameter(Mandatory = $true)][int]$Seconds,
        [Parameter(Mandatory = $true)][ValidateSet('Smoke', 'Preflight', 'Formal')][string]$Purpose,
        [Parameter(Mandatory = $true)][System.Diagnostics.Process]$Backend,
        [int]$WallSlackSeconds = $BaselineGatlingWallSlackSeconds,
        [int]$DrainDeadlineSeconds = $BaselineDrainSeconds
    )
    $ErrorActionPreference = 'Stop'
    $contract = Get-BaselineDriverContract -RunDir $RunDir -Prefix $Prefix -Port $Port `
        -Users $Users -Seconds $Seconds -Purpose $Purpose
    if ($WallSlackSeconds -lt 1) { throw 'Baseline driver needs a positive Gatling wall-clock slack in seconds.' }
    if ($DrainDeadlineSeconds -lt 1) { throw 'Baseline driver needs a positive drain deadline in seconds.' }
    if ($null -eq $Backend -or -not $Backend.Id) { throw 'Baseline driver needs the owned backend process.' }
    $paths = Get-ChatAgentPaths
    $exitCodePath = Join-Path $contract.RunDir 'gatling-exit-code.txt'
    $runLogPath = Join-Path $contract.RunDir 'run.log'
    # A superseded attempt may have left this file behind; a stale zero must never be
    # read as this attempt's outcome, and Start-Process will not clear it.
    Remove-Item -LiteralPath $exitCodePath -Force -ErrorAction SilentlyContinue
    $gatlingCommand = New-BaselineGatlingCommand -Contract $contract -MavenRoot $paths.MavenRoot `
        -ExitCodePath $exitCodePath

    $env:CHATAGENT_LOAD_USER_PREFIX = $contract.Prefix
    $env:CHATAGENT_LOAD_CONCURRENT_USERS = [string]$contract.Users
    $env:CHATAGENT_LOAD_HOLD_SECONDS = [string]$contract.Seconds
    $env:CHATAGENT_E2E_AWAIT_SECONDS = [string]$BaselineTurnAwaitSeconds
    $env:CHATAGENT_TURN_OUTCOME_PATH = Join-Path $contract.RunDir 'turn-outcomes.json'
    $env:CHATAGENT_TURN_SAMPLES_PATH = Join-Path $contract.RunDir 'turn-samples.json'

    $samples = [System.Collections.Generic.List[object]]::new()
    $gatling = $null
    try {
        $encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($gatlingCommand))
        $gatling = Start-Process -FilePath 'powershell.exe' `
            -ArgumentList @('-NoProfile', '-NonInteractive', '-EncodedCommand', $encoded) `
            -WorkingDirectory $paths.MavenRoot -WindowStyle Hidden `
            -RedirectStandardOutput (Join-Path $contract.RunDir 'gatling.out.log') `
            -RedirectStandardError (Join-Path $contract.RunDir 'gatling.err.log') -PassThru

        # BP-06 / AC-06: the child owns its whole Maven tree, so the driver bounds it
        # with hold + slack wall time and kills the tree (not just the wrapper) on expiry.
        $wallMs = ([long]$contract.Seconds + [long]$WallSlackSeconds) * 1000L
        Add-Content -LiteralPath $runLogPath -Value ('gatlingWallTimeoutMs=' + $wallMs)
        $watch = [System.Diagnostics.Stopwatch]::StartNew()
        $nextTickMs = 0L
        $wallTimedOut = $false
        while ($true) {
            $gatling.Refresh()
            if ($gatling.HasExited) { break }
            $samples.Add((Get-BaselineResourceSample -Backend $Backend))
            if ($watch.ElapsedMilliseconds -ge $wallMs) { $wallTimedOut = $true; break }
            $nextTickMs += $BaselineSampleIntervalMs
            $remainingMs = $nextTickMs - $watch.ElapsedMilliseconds
            if ($remainingMs -gt 0) { Start-Sleep -Milliseconds ([int]$remainingMs) }
        }
        if ($wallTimedOut) {
            # The tree must be enumerated before the kill: after the wrapper dies,
            # no parent lookup can reveal the descendants that outlived it.
            $tree = Stop-BaselineProcessTree -ProcessId $gatling.Id
            $residue = Wait-BaselineProcessTreeGone -ProcessIds $tree
            Add-Content -LiteralPath $runLogPath -Value ('gatlingWallTimedOut=1 residuePids=' + $residue)
            if ($samples.Count -ge $BaselineDrainZeroSamples) {
                Write-BaselineResourceEvidence -RunDir $contract.RunDir -Samples $samples
            }
            throw "Baseline Gatling exceeded its wall-clock deadline of $($contract.Seconds) s hold + $WallSlackSeconds s slack."
        }
        $gatling.WaitForExit()

        $outcome = Get-BaselineGatlingOutcome -RunDir $contract.RunDir
        Add-Content -LiteralPath $runLogPath -Value ('gatlingExitCode=' + $outcome.ExitCode)
        Add-Content -LiteralPath $runLogPath -Value ('gatlingKoPercent=' + $outcome.KoPercent)
        if ($outcome.ExitCode -ne 0) {
            if ($samples.Count -ge $BaselineDrainZeroSamples) {
                Write-BaselineResourceEvidence -RunDir $contract.RunDir -Samples $samples
            }
            throw "Baseline Gatling run failed with exit code $($outcome.ExitCode) (global KO $($outcome.KoPercent)%)."
        }

        $sampler = { Get-BaselineResourceSample -Backend $Backend }.GetNewClosure()
        $drained = Wait-BaselineDrain -Sampler $sampler -Samples $samples -DeadlineSeconds $DrainDeadlineSeconds
        Add-Content -LiteralPath $runLogPath -Value ('baselineDrained=' + [bool]$drained)
        Write-BaselineResourceEvidence -RunDir $contract.RunDir -Samples $samples
        if (-not $drained) {
            throw 'Baseline drain did not reach zero queues, permits and pending Outbox within the bounded 60 s window.'
        }
        # BP-05 / AC-05: the drain's own observations are not trusted as the final
        # cleanliness claim; one independent read-only assertion re-checks the stack.
        $null = Assert-ChatAgentLoadStackClean
        Add-Content -LiteralPath $runLogPath -Value 'baselineStackCleanVerified=True'
        return [pscustomobject]@{ KoPercent = $outcome.KoPercent; Drained = [bool]$drained }
    } finally {
        Remove-Item Env:CHATAGENT_LOAD_USER_PREFIX, Env:CHATAGENT_LOAD_CONCURRENT_USERS,
            Env:CHATAGENT_LOAD_HOLD_SECONDS, Env:CHATAGENT_E2E_AWAIT_SECONDS,
            Env:CHATAGENT_TURN_OUTCOME_PATH, Env:CHATAGENT_TURN_SAMPLES_PATH -ErrorAction SilentlyContinue
        if ($gatling) {
            $gatling.Refresh()
            if (-not $gatling.HasExited) { Stop-BaselineProcessTree -ProcessId $gatling.Id | Out-Null }
        }
    }
}
