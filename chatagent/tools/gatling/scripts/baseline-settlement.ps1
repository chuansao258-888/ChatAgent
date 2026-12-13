# BP-06 / BP-D07 baseline settlement gate (offline: pure run-directory joins).
# Complete-BaselineEvidence runs after injection/drain and before the backend
# process stops. It joins the client ledger (Get-BaselineAccounting), the
# durable database verdict (Invoke-TurnReconciliation) and the sampler evidence
# (Assert-BaselineResources, which carries the actual t_chat_turn_metric counts
# plus effective Outbox retention and model-call totals), cross-checks every
# client total against the reconciled totals, refuses a run whose evidence is
# incomplete, and writes the internal v4 summary to evidence.json.
# Smoke is a 1-user single-turn chain probe: the sustained-replenishment window
# is not asserted for it; its injection-derived window must stay short.
# Non-Smoke purposes additionally gate the declared injection curve directly
# through Assert-BaselineInjectionCurve (BP-05), using the already-parsed
# injection.json so the file path convention stays inside baseline-accounting.ps1.
# The caller dot-sources limiter-run-support.ps1, turn-reconciliation.ps1,
# baseline-accounting.ps1 and baseline-resources.ps1 first. No secrets, network,
# Docker or Maven access happens here. Windows PowerShell 5.1.

$BaselineWorkloadVersion = 'single-turn-closed-v4'
$BaselineSmokeMaxWindowSeconds = 120

function Test-BaselineIntegerValue {
    # PS 5.1 ConvertFrom-Json widens epoch-scale integers to double, so validate
    # by formatted text instead of a hard [long] type test.
    param([object]$Value)
    if ($null -eq $Value -or $Value -is [bool]) { return $false }
    if ($Value -is [long] -or $Value -is [int]) { return $true }
    if ($Value -is [double] -or $Value -is [decimal]) {
        return ([double]$Value -eq [math]::Floor([double]$Value)) -and (-not [double]::IsInfinity([double]$Value))
    }
    return ([string]$Value -match '^-?[0-9]+$')
}

function Get-BaselineInjectionClock {
    param([Parameter(Mandatory = $true)][string]$RunDir)
    $path = Join-Path $RunDir 'injection.json'
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        throw "BP-06 evidence is corrupt: run directory '$RunDir' is missing injection.json."
    }
    try {
        $clock = Get-Content -Raw -LiteralPath $path | ConvertFrom-Json
    } catch {
        throw "BP-06 evidence is corrupt: injection.json is not valid JSON ($_)".Replace("`r`n", ' ')
    }
    foreach ($name in @('startMs', 'lastMs')) {
        $property = $clock.PSObject.Properties[$name]
        if ($null -eq $property -or -not (Test-BaselineIntegerValue $property.Value)) {
            throw "BP-06 evidence is corrupt: injection '$name' must be an integer."
        }
    }
    if ([long]$clock.lastMs -lt [long]$clock.startMs) {
        throw 'BP-06 evidence is corrupt: injection lastMs precedes startMs.'
    }
    $clock
}

function Get-BaselineEvidenceSampleEndMs {
    param([Parameter(Mandatory = $true)][string]$RunDir, [Parameter(Mandatory = $true)][long]$StartMs)
    $path = Join-Path $RunDir 'resources.json'
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        throw 'BP-06 evidence is corrupt: resources.json is missing.'
    }
    try {
        # PS 5.1 wraps a JSON array document in an extra Object[]; the pipeline
        # enumeration unwraps exactly one level, matching baseline-resources.ps1.
        $rows = @(Get-Content -Raw -LiteralPath $path | ConvertFrom-Json | ForEach-Object { $_ })
    } catch {
        throw "BP-06 evidence is corrupt: resources.json is not valid JSON ($_)".Replace("`r`n", ' ')
    }
    if ($rows.Count -eq 0) {
        throw 'BP-06 evidence is corrupt: resources.json contains no samples.'
    }
    $last = $rows[-1]
    if ($null -eq $last) {
        throw 'BP-06 evidence is corrupt: the last resources.json sample is null.'
    }
    $property = $last.PSObject.Properties['timestampMs']
    if ($null -eq $property -or -not (Test-BaselineIntegerValue $property.Value)) {
        throw 'BP-06 evidence is corrupt: the last resources.json sample has no numeric timestampMs.'
    }
    $endMs = [long]$property.Value
    if ($endMs -le $StartMs) {
        throw 'BP-06 evidence is corrupt: resources.json does not extend past the injection window start.'
    }
    $endMs
}

function Complete-BaselineEvidence {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory = $true)][string]$RunDir,
        [Parameter(Mandatory = $true)][string]$Prefix,
        [Parameter(Mandatory = $true)][int]$Users,
        [Parameter(Mandatory = $true)][int]$Seconds,
        [Parameter(Mandatory = $true)][string]$Purpose,
        [Parameter(Mandatory = $true)][int]$Port,
        [double]$KoPercent = 0
    )
    if (-not (Test-Path -LiteralPath $RunDir -PathType Container)) {
        throw "BP-06 evidence is corrupt: run directory '$RunDir' is missing."
    }
    if ($Prefix -cnotmatch '^capacity-[0-9a-f]{12}$') {
        throw 'BP-06 settlement needs the exact lowercase generated run prefix.'
    }
    if ($Port -lt 1 -or $Port -gt 65535) { throw 'BP-06 settlement needs a valid backend port.' }
    if ($Purpose -cnotin @('Smoke', 'Preflight', 'Formal')) {
        throw "BP-06 settlement purpose '$Purpose' is not Smoke, Preflight or Formal."
    }
    if ($Users -lt 1 -or $Seconds -lt 1) {
        throw 'BP-06 settlement needs a positive workload width and window length.'
    }
    if ($KoPercent -lt 0 -or $KoPercent -gt 100) { throw 'BP-06 settlement needs KO percent inside [0, 100].' }
    $evidencePath = Join-Path $RunDir 'evidence.json'
    if (Test-Path -LiteralPath $evidencePath -PathType Leaf) {
        throw 'BP-06 settlement refuses to re-settle a run directory that already has evidence.json.'
    }

    $clock = Get-BaselineInjectionClock -RunDir $RunDir
    $windowStartMs = [long]$clock.startMs

    $windowSeconds = $Seconds
    if ($Purpose -eq 'Smoke') {
        # AC-06: one virtual user, one complete chain; no sustained-replenishment claim.
        if ($Users -ne 1) { throw 'BP-06 smoke settlement is restricted to exactly one virtual user.' }
        $injectedSeconds = [int][math]::Ceiling(([long]$clock.lastMs - $windowStartMs) / 1000.0)
        if ($injectedSeconds -lt 1) { $injectedSeconds = 1 }
        if ($injectedSeconds -gt $BaselineSmokeMaxWindowSeconds) {
            throw "BP-06 smoke injection lasted $injectedSeconds s; the single-turn chain probe must stay under $BaselineSmokeMaxWindowSeconds s."
        }
        $windowSeconds = $injectedSeconds
    } else {
        # BP-05: sustained purposes must prove the exact per-second closed width,
        # the replenishment past the declared width and the scheduler tail.
        Assert-BaselineInjectionCurve -Injection $clock -Users $Users -Seconds $Seconds
    }

    $accounting = Get-BaselineAccounting -RunDir $RunDir -Seconds $windowSeconds -Users $Users -KoPercent $KoPercent

    $reconciled = Invoke-TurnReconciliation -RunDir $RunDir -Prefix $Prefix
    $comparisons = @(
        @('submitted', $accounting.submitted, $reconciled.submitted),
        @('successful', $accounting.successful, $reconciled.successful),
        @('terminalFailed', $accounting.others.terminalFailed, $reconciled.terminalFailed),
        @('timedOut', $accounting.others.timedOut, $reconciled.timedOut),
        @('interrupted', $accounting.others.interrupted, $reconciled.interrupted),
        @('finalInFlight', $accounting.others.finalInFlight, $reconciled.finalInFlight)
    )
    foreach ($row in $comparisons) {
        if ([long]$row[1] -ne [long]$row[2]) {
            throw "BP-06 totals disagree: client $($row[0])=$($row[1]) but reconciled $($row[0])=$($row[2])."
        }
    }
    if ($accounting.successful -ne $reconciled.successful) {
        throw 'BP-06 reconciliation did not return the client success count.'
    }
    # BP-04/P1-B: deliveryFailed is the client SSE delivery subset of terminalFailed
    # and durableSuccessful is the database SUCCESS total; both must be reported
    # integers, and the durable authority must reconcile against the client ledger.
    foreach ($field in @('deliveryFailed', 'durableSuccessful')) {
        if ($null -eq $reconciled.PSObject.Properties[$field] -or
            -not (Test-BaselineIntegerValue $reconciled.$field)) {
            throw "BP-06 reconciliation evidence is incomplete: reconciled $field must be a reported integer."
        }
    }
    if ([long]$reconciled.deliveryFailed -lt 0 -or
        [long]$reconciled.deliveryFailed -gt [long]$reconciled.terminalFailed) {
        throw "BP-06 deliveryFailed=$($reconciled.deliveryFailed) escapes [0, terminalFailed=$($reconciled.terminalFailed)]."
    }
    if ([long]$reconciled.successful + [long]$reconciled.deliveryFailed -gt [long]$reconciled.durableSuccessful -or
        [long]$reconciled.durableSuccessful -gt [long]$reconciled.submitted) {
        throw "BP-06 durable SUCCESS total $($reconciled.durableSuccessful) escapes successful+deliveryFailed=$($reconciled.successful + $reconciled.deliveryFailed) .. submitted=$($reconciled.submitted)."
    }

    if ($Purpose -eq 'Smoke') {
        if ($accounting.submitted -ne 1 -or $accounting.successful -ne 1) {
            throw 'BP-06 smoke settlement needs exactly one submitted and one fully reconciled turn.'
        }
    }

    $windowEndMs = Get-BaselineEvidenceSampleEndMs -RunDir $RunDir -StartMs $windowStartMs
    $resources = Assert-BaselineResources -RunDir $RunDir -StartMs $windowStartMs -EndMs $windowEndMs

    # BP-04: the effective Outbox retention must be >= 1 day and cover this run,
    # otherwise SENT rows may have been swept before settlement.
    if (-not $resources.retentionCoversRun) {
        throw "BP-06 effective Outbox retention $($resources.retentionDays) d does not cover the run span $([long]$windowEndMs - $windowStartMs) ms."
    }
    if ($accounting.successful -gt 0) {
        # BP-03: every client-successful turn went through planner and final
        # generation, so each sampler-persisted stage total is a floor.
        foreach ($stage in @('plannerCalls', 'finalCalls')) {
            if ([long]$resources.$stage -lt [long]$accounting.successful) {
                throw "BP-06 model-call verification failed: $stage=$($resources.$stage) is below $($accounting.successful) client-successful turns."
            }
        }
    }
    if ($Purpose -eq 'Smoke') {
        # AC-03: a Smoke run is exactly one complete chain, so the cumulative
        # planner/final stage totals must be exactly 1; the >= successful floor
        # alone would accept a snapshot polluted by traffic outside this run.
        foreach ($stage in @('plannerCalls', 'finalCalls')) {
            if ([long]$resources.$stage -ne 1) {
                throw "BP-06 smoke model-call verification failed: one-turn Smoke requires exact $stage=1 but observed '$($resources.$stage)'."
            }
        }
    }
    # BP-L4 / AC-03: the B0 workload declares no tools, so the runtime reaches
    # streamFinalAnswer without any ReAct tool decision (empty availableTools
    # path). A positive or missing decision total means the measured run was not
    # the declared no-tool workload, so it voids the evidence.
    foreach ($stage in @('decisionCalls', 'decisionNanos')) {
        $value = $resources.$stage
        if ($null -eq $value -or [long]$value -ne 0) {
            throw "BP-06 model-call verification failed: no-tool B0 requires $stage=0 but observed '$value'."
        }
    }

    $evidence = [ordered]@{
        schemaVersion   = 1
        workloadVersion = $BaselineWorkloadVersion
        purpose         = $Purpose
        prefix          = $Prefix
        port            = $Port
        users           = $Users
        declaredSeconds = $Seconds
        windowSeconds   = $windowSeconds
        windowStartMs   = $windowStartMs
        windowEndMs     = $windowEndMs
        koPercent       = $KoPercent
        submitted       = $accounting.submitted
        successful      = $accounting.successful
        terminalFailed  = $accounting.others.terminalFailed
        deliveryFailed  = $reconciled.deliveryFailed
        durableSuccessful = $reconciled.durableSuccessful
        timedOut        = $accounting.others.timedOut
        interrupted     = $accounting.others.interrupted
        finalInFlight   = $accounting.others.finalInFlight
        setupFailed     = $accounting.setupFailed
        entered         = $accounting.entered
        tailCompleted   = $accounting.tailCompleted
        windowTps       = $accounting.windowTps
        completionRatio = $accounting.completionRatio
        percentiles     = $accounting.percentiles
        reconciled      = $true
        performancePassed = $accounting.performancePassed
        resources       = [ordered]@{
            resourceSampleCount          = $resources.resourceSampleCount
            poolSampleCount              = $resources.poolSampleCount
            backendCpuMs                 = $resources.backendCpuMs
            backendCpuMsPerSecond        = $resources.backendCpuMsPerSecond
            logicalProcessors            = $resources.logicalProcessors
            peakBackendWorkingSetBytes   = $resources.peakBackendWorkingSetBytes
            minAvailableMemoryBytes      = $resources.minAvailableMemoryBytes
            finalReady                   = $resources.finalReady
            finalUnacknowledged          = $resources.finalUnacknowledged
            finalPermits                 = $resources.finalPermits
            finalPendingOutbox           = $resources.finalPendingOutbox
            drained                      = $resources.drained
            hikariMaximumPoolSize        = $resources.hikariMaximumPoolSize
            poolPeakActive               = $resources.poolPeakActive
            poolPeakPending              = $resources.poolPeakPending
            poolLastActive               = $resources.poolLastActive
            poolLastIdle                 = $resources.poolLastIdle
            poolLastPending              = $resources.poolLastPending
            retentionDays                = $resources.retentionDays
            retentionCoversRun           = $resources.retentionCoversRun
            plannerCalls                 = $resources.plannerCalls
            decisionCalls                = $resources.decisionCalls
            finalCalls                   = $resources.finalCalls
            plannerNanos                 = $resources.plannerNanos
            decisionNanos                = $resources.decisionNanos
            finalNanos                   = $resources.finalNanos
        }
    }
    $json = ($evidence | ConvertTo-Json -Depth 6) -replace "`r`n", "`n"
    [System.IO.File]::WriteAllText($evidencePath, $json + "`n", (New-Object System.Text.UTF8Encoding($false)))

    [pscustomobject]@{
        submitted         = $accounting.submitted
        successful        = $accounting.successful
        performancePassed = $accounting.performancePassed
        windowTps         = $accounting.windowTps
        tailCompleted     = $accounting.tailCompleted
        completionRatio   = $accounting.completionRatio
        windowSeconds     = $windowSeconds
        evidencePath      = $evidencePath
    }
}
