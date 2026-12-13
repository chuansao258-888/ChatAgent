# BP-06 / BP-D07 settlement contract. Drives Complete-BaselineEvidence through the
# real baseline-accounting join plus synthetic run directories. Only the two
# out-of-scope authorities are stubbed here (their owners are dot-sourced by the
# merged caller): Invoke-TurnReconciliation and Assert-BaselineResources. The
# stubs enforce the real parameter contracts so signature drift fails loudly.
# No backend, services, secrets, Docker or network access. Windows PowerShell 5.1.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'baseline-accounting.ps1')
. (Join-Path $PSScriptRoot 'baseline-settlement.ps1')

$pass = 0
$failures = [System.Collections.Generic.List[string]]::new()
$T0 = [long]1735000000000
$PREFIX = 'capacity-012345abcdef'
$testRoot = Join-Path $env:TEMP ('chatagent-baseline-settlement-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force -Path $testRoot | Out-Null

# --- stubbed authority state -------------------------------------------------
$script:reconcileCounts = $null   # $null => mirror the client ledger exactly
$script:reconcileCalls = 0
$script:resourceOverrides = @{}   # keys override the healthy resource verdict
$script:resourceArgs = $null

function Invoke-TurnReconciliation {
    param([string]$RunDir, [string]$Prefix)
    if (-not (Test-Path -LiteralPath (Join-Path $RunDir 'turn-ledger.jsonl') -PathType Leaf)) {
        throw 'BP-04 missing or malformed injection or turn ledger.'
    }
    if ($Prefix -cnotmatch '^capacity-[0-9a-f]{12}$') { throw 'BP-04 invalid run prefix.' }
    $script:reconcileCalls++
    $lines = @(Get-Content -LiteralPath (Join-Path $RunDir 'turn-ledger.jsonl') |
        Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
    # Mirror the real database-authority clock invariants (turn-reconciliation.ps1):
    # no setup failures and entered == submitted == the ledger line count.
    $clock = Get-Content -Raw -LiteralPath (Join-Path $RunDir 'injection.json') | ConvertFrom-Json
    if ($lines.Count -eq 0 -or [long]$clock.setupFailed -ne 0 -or
        [long]$clock.entered -ne $lines.Count -or [long]$clock.submitted -ne $lines.Count) {
        throw 'BP-04 setup failures or incomplete submitted denominator.'
    }
    if ($null -ne $script:reconcileCounts) { return [pscustomobject]$script:reconcileCounts }
    $counts = [ordered]@{submitted=0; successful=0; terminalFailed=0; timedOut=0; interrupted=0; finalInFlight=0; deliveryFailed=0; durableSuccessful=0}
    foreach ($line in $lines) {
        $row = $line | ConvertFrom-Json
        $counts['submitted']++
        $counts[[string]$row.outcome]++
        # Database-authority mirror: every terminal outcome is a persisted durable
        # row, and the worst-case delivery subset equals the terminal total.
        $counts['durableSuccessful']++
        if ($row.outcome -ceq 'terminalFailed') { $counts['deliveryFailed']++ }
    }
    [pscustomobject]$counts
}

function Assert-BaselineResources {
    param([string]$RunDir, [long]$StartMs, [long]$EndMs)
    if ($EndMs -le $StartMs) { throw 'Baseline window end must be after its start.' }
    if (-not (Test-Path -LiteralPath (Join-Path $RunDir 'resources.json') -PathType Leaf)) {
        throw 'Baseline resources evidence is missing resources.json.'
    }
    if (-not (Test-Path -LiteralPath (Join-Path $RunDir 'pool.jsonl') -PathType Leaf)) {
        throw 'Baseline resources evidence is missing pool.jsonl.'
    }
    $script:resourceArgs = [pscustomobject]@{StartMs=$StartMs; EndMs=$EndMs}
    $healthy = [ordered]@{
        resourceSampleCount = 12; poolSampleCount = 12
        backendCpuMs = 45000; backendCpuMsPerSecond = 750.0; logicalProcessors = 16
        peakBackendWorkingSetBytes = 1073741824; minAvailableMemoryBytes = 8589934592
        finalReady = 0; finalUnacknowledged = 0; finalPermits = 0; finalPendingOutbox = 0
        drained = $true
        hikariMaximumPoolSize = 10; poolPeakActive = 6; poolPeakPending = 2
        poolLastActive = 0; poolLastIdle = 10; poolLastPending = 0
        retentionDays = 7; retentionCoversRun = $true
        # Cumulative since-start snapshots (BP-05 fix): last-snapshot stage totals.
        # BP-L4 / AC-03: B0 declares no tools, so a valid run has planner == final
        # == successes and zero decision calls and nanos.
        plannerCalls = 8; decisionCalls = 0; finalCalls = 8
        plannerNanos = 500000000; decisionNanos = 0; finalNanos = 500000000
    }
    foreach ($key in $script:resourceOverrides.Keys) {
        if (-not $healthy.Contains($key)) { throw "Unknown resource override '$key'." }
        $healthy[$key] = $script:resourceOverrides[$key]
    }
    [pscustomobject]$healthy
}

# --- fixtures ----------------------------------------------------------------
function Assert-True([string]$Name, $Condition) {
    if ($Condition) { $script:pass++ } else { $script:failures.Add("expected pass: $Name") }
}

function Assert-Equal([string]$Name, $Expected, $Actual) {
    if ($Expected -eq $Actual) { $script:pass++ } else { $script:failures.Add("$Name expected '$Expected' got '$Actual'") }
}

function Assert-Throws([string]$Name, [scriptblock]$Body) {
    $threw = $false
    try { & $Body | Out-Null } catch { $threw = $true }
    if ($threw) { $script:pass++ } else { $script:failures.Add("expected abort: $Name") }
}

function Reset-StubState {
    $script:reconcileCounts = $null
    $script:reconcileCalls = 0
    $script:resourceOverrides = @{}
    $script:resourceArgs = $null
}

function New-LedgerLine {
    param([string]$TurnId, [long]$SubmittedMs = $T0, [object]$HttpMs = 50, [object]$FirstTextMs = 90,
          [object]$DoneMs = 200, [string]$Http = 'OK', [string]$Sse = 'SUCCESS',
          [bool]$HasContent = $true, [string]$Outcome = 'successful')
    $row = [ordered]@{
        sessionId = "session-$TurnId"; turnId = $TurnId; username = "$PREFIX-$TurnId-abc"
        submittedMs = $SubmittedMs; httpMs = $HttpMs; firstTextMs = $FirstTextMs; doneMs = $DoneMs
        http = $Http; sse = $Sse; hasContent = $HasContent; outcome = $Outcome
    }
    return ($row | ConvertTo-Json -Compress)
}

function New-RunDir {
    param([string[]]$Lines, [int]$Users = 5, [int]$Seconds = 60, [long]$StartMs = $T0,
          [long]$LastMs = -1, [object[]]$Active = $null)
    $dir = Join-Path $testRoot ([guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $nonBlank = @($Lines | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
    Set-Content -LiteralPath (Join-Path $dir 'turn-ledger.jsonl') -Value $nonBlank -Encoding ascii
    $effectiveActive = if ($null -ne $Active) { @($Active) } else { @(1..$Seconds | ForEach-Object { $Users }) }
    $effectiveLast = if ($LastMs -ge 0) { $LastMs } else { $StartMs + ($effectiveActive.Count * 1000) - 1 }
    # CapacityLedger reality: setupFailed = entered - submitted, so a clean run
    # records entered == submitted == the ledger line count. A sustained fixture
    # therefore needs more ledger lines (re-entries) than the closed width.
    $effectiveEntered = [long]$nonBlank.Count
    $injection = [ordered]@{
        startMs = $StartMs; lastMs = $effectiveLast; entered = $effectiveEntered
        setupFailed = 0; submitted = $nonBlank.Count; active = $effectiveActive
    }
    Set-Content -LiteralPath (Join-Path $dir 'injection.json') -Value ($injection | ConvertTo-Json -Compress -Depth 5) -Encoding ascii
    # Last sample defines the evidence end; earlier rows only need to exist.
    $resources = @(
        [ordered]@{ timestampMs = $StartMs },
        [ordered]@{ timestampMs = $effectiveLast }
    )
    Set-Content -LiteralPath (Join-Path $dir 'resources.json') -Value ($resources | ConvertTo-Json -Compress -Depth 5) -Encoding ascii
    $pool = [ordered]@{ timestampMs = $StartMs; active = 3; idle = 7; pending = 0; max = 10 }
    Set-Content -LiteralPath (Join-Path $dir 'pool.jsonl') -Value ($pool | ConvertTo-Json -Compress) -Encoding ascii
    return $dir
}

function Complete-Good {
    param([string]$Dir, [int]$Users = 5, [int]$Seconds = 60, [string]$Purpose = 'Formal', [double]$Ko = 0)
    Complete-BaselineEvidence -RunDir $Dir -Prefix $PREFIX -Users $Users -Seconds $Seconds `
        -Purpose $Purpose -Port 18080 -KoPercent $Ko
}

function New-GoodLines {
    # 8 turns for a 5-user closed width proves the sustained re-entry the real
    # injection curve gate requires (entered must exceed the declared width).
    param([long[]]$DoneMsList = @(100, 200, 300, 400, 500, 600, 700, 800))
    $lines = @()
    for ($i = 0; $i -lt $DoneMsList.Count; $i++) {
        $lines += New-LedgerLine -TurnId ('t' + $i) -DoneMs $DoneMsList[$i]
    }
    return $lines
}

try {
    # BP06-A happy Formal path: joined totals, returned shape, evidence.json content.
    Reset-StubState
    $dirA = New-RunDir -Lines @(New-GoodLines) -Seconds 60
    $r = Complete-Good -Dir $dirA
    Assert-Equal 'BP06-A submitted' 8 $r.submitted
    Assert-Equal 'BP06-A successful' 8 $r.successful
    Assert-True 'BP06-A performancePassed' $r.performancePassed
    Assert-Equal 'BP06-A windowTps' (8 / 60) $r.windowTps
    Assert-Equal 'BP06-A tailCompleted' 0 $r.tailCompleted
    Assert-Equal 'BP06-A reconcile calls' 1 $script:reconcileCalls
    Assert-True 'BP06-A evidence written' (Test-Path -LiteralPath $r.evidencePath -PathType Leaf)
    $ev = Get-Content -Raw -LiteralPath $r.evidencePath | ConvertFrom-Json
    Assert-Equal 'BP06-A schemaVersion' 1 $ev.schemaVersion
    Assert-Equal 'BP06-A workloadVersion' 'single-turn-closed-v4' $ev.workloadVersion
    Assert-Equal 'BP06-A purpose' 'Formal' $ev.purpose
    Assert-Equal 'BP06-A reconciled' $true $ev.reconciled
    Assert-Equal 'BP06-A evidence submitted' 8 $ev.submitted
    Assert-Equal 'BP06-A evidence successful' 8 $ev.successful
    Assert-True 'BP06-A evidence delivery fields' (
        $ev.PSObject.Properties['deliveryFailed'] -ne $null -and $ev.PSObject.Properties['durableSuccessful'] -ne $null)
    Assert-Equal 'BP06-A evidence deliveryFailed' 0 $ev.deliveryFailed
    Assert-Equal 'BP06-A evidence durableSuccessful' 8 $ev.durableSuccessful
    Assert-True 'BP06-A evidence exact stage counts' (
        $ev.resources.plannerCalls -eq 8 -and $ev.resources.decisionCalls -eq 0 -and $ev.resources.finalCalls -eq 8)
    # windowTps crosses a JSON round trip, so compare with tolerance, not bit equality.
    Assert-True 'BP06-A evidence windowTps' ([math]::Abs([double]$ev.windowTps - (8 / 60)) -lt 1e-9)
    Assert-Equal 'BP06-A evidence performancePassed' $true $ev.performancePassed
    Assert-Equal 'BP06-A evidence retentionDays' 7 $ev.resources.retentionDays
    Assert-Equal 'BP06-A evidence windowStartMs' $T0 $ev.windowStartMs
    Assert-Equal 'BP06-A evidence sample end used' ($T0 + 59999) $script:resourceArgs.EndMs
    Assert-Equal 'BP06-A evidence port' 18080 $ev.port

    # BP06-B no BOM: the file must start directly with the JSON brace (BP-06 byte contract).
    $bytes = [System.IO.File]::ReadAllBytes($r.evidencePath)
    Assert-True 'BP06-B utf-8 without BOM' ($bytes.Length -gt 1 -and $bytes[0] -eq 0x7B)
    Assert-True 'BP06-B lf only' ((Get-Content -Raw -LiteralPath $r.evidencePath).IndexOf("`r") -lt 0)

    # BP06-C client total drift is rejected before any evidence file exists.
    Reset-StubState
    $script:reconcileCounts = [ordered]@{submitted=8; successful=7; terminalFailed=1; timedOut=0; interrupted=0; finalInFlight=0; deliveryFailed=0; durableSuccessful=8}
    $dirC = New-RunDir -Lines @(New-GoodLines)
    Assert-Throws 'BP06-C success total drift aborts' { Complete-Good -Dir $dirC }
    Assert-True 'BP06-C no evidence after drift' (-not (Test-Path -LiteralPath (Join-Path $dirC 'evidence.json')))
    Reset-StubState
    $script:reconcileCounts = [ordered]@{submitted=7; successful=7; terminalFailed=0; timedOut=0; interrupted=0; finalInFlight=0; deliveryFailed=0; durableSuccessful=7}
    Assert-Throws 'BP06-C submitted total drift aborts' { Complete-Good -Dir (New-RunDir -Lines @(New-GoodLines)) }

    # BP06-D model-call floor: cumulative stage snapshots must be at least the
    # reconciled success count, and the exact stage counts land in evidence.json.
    Reset-StubState
    $script:resourceOverrides = @{finalCalls = 7}
    Assert-Throws 'BP06-D final calls below successes aborts' { Complete-Good -Dir (New-RunDir -Lines @(New-GoodLines)) }
    Reset-StubState
    $script:resourceOverrides = @{plannerCalls = 7}
    Assert-Throws 'BP06-D planner calls below successes aborts' { Complete-Good -Dir (New-RunDir -Lines @(New-GoodLines)) }
    # BP-L4 / AC-03: no-tool B0 must record exactly zero decision calls and nanos;
    # a positive or missing total voids the run.
    Reset-StubState
    $script:resourceOverrides = @{decisionCalls = 8}
    Assert-Throws 'BP06-D positive decision calls abort on no-tool B0' { Complete-Good -Dir (New-RunDir -Lines @(New-GoodLines)) }
    Reset-StubState
    $script:resourceOverrides = @{decisionCalls = $null}
    Assert-Throws 'BP06-D missing decision calls abort on no-tool B0' { Complete-Good -Dir (New-RunDir -Lines @(New-GoodLines)) }
    Reset-StubState
    $script:resourceOverrides = @{decisionNanos = 600000000}
    Assert-Throws 'BP06-D positive decision nanos abort on no-tool B0' { Complete-Good -Dir (New-RunDir -Lines @(New-GoodLines)) }
    Reset-StubState
    $script:resourceOverrides = @{decisionNanos = $null}
    Assert-Throws 'BP06-D missing decision nanos abort on no-tool B0' { Complete-Good -Dir (New-RunDir -Lines @(New-GoodLines)) }
    Reset-StubState
    $script:resourceOverrides = @{plannerCalls = 8; decisionCalls = 0; finalCalls = 8}
    $rD = Complete-Good -Dir (New-RunDir -Lines @(New-GoodLines))
    $evD = Get-Content -Raw -LiteralPath $rD.evidencePath | ConvertFrom-Json
    Assert-True 'BP06-D equal stage floors pass with exact evidence counts' (
        $rD.successful -eq 8 -and $evD.resources.plannerCalls -eq 8 -and
        $evD.resources.decisionCalls -eq 0 -and $evD.resources.decisionNanos -eq 0 -and
        $evD.resources.finalCalls -eq 8)

    # BP06-E retention: effective Outbox retention must cover the run (BP-04).
    Reset-StubState
    $script:resourceOverrides = @{retentionCoversRun = $false}
    Assert-Throws 'BP06-E retention not covering run aborts' { Complete-Good -Dir (New-RunDir -Lines @(New-GoodLines)) }

    # BP06-F missing evidence pieces abort and never settle.
    Reset-StubState
    $dirF1 = New-RunDir -Lines @(New-GoodLines)
    Remove-Item -LiteralPath (Join-Path $dirF1 'resources.json') -Force
    Assert-Throws 'BP06-F missing resources.json aborts' { Complete-Good -Dir $dirF1 }
    Reset-StubState
    $dirF2 = New-RunDir -Lines @(New-GoodLines)
    Remove-Item -LiteralPath (Join-Path $dirF2 'injection.json') -Force
    Assert-Throws 'BP06-F missing injection.json aborts' { Complete-Good -Dir $dirF2 }
    Reset-StubState
    Assert-Throws 'BP06-F missing run directory aborts' {
        Complete-Good -Dir (Join-Path $testRoot 'not-there')
    }

    # BP06-G a run directory is settled exactly once.
    Reset-StubState
    $dirG = New-RunDir -Lines @(New-GoodLines)
    $null = Complete-Good -Dir $dirG
    Reset-StubState
    Assert-Throws 'BP06-G second settlement aborts' { Complete-Good -Dir $dirG }

    # BP06-H invalid parameter surface.
    Reset-StubState
    $dirH = New-RunDir -Lines @(New-GoodLines)
    Assert-Throws 'BP06-H uppercase prefix aborts' {
        Complete-BaselineEvidence -RunDir $dirH -Prefix 'capacity-012345ABCDEF' -Users 5 -Seconds 60 -Purpose 'Formal' -Port 18080
    }
    Assert-Throws 'BP06-H unknown purpose aborts' { Complete-Good -Dir $dirH -Purpose 'Pressure' }
    Assert-Throws 'BP06-H bad port aborts' {
        Complete-BaselineEvidence -RunDir $dirH -Prefix $PREFIX -Users 5 -Seconds 60 -Purpose 'Formal' -Port 0
    }

    # BP06-I Smoke: 1 user single turn, injected window replaces the declared
    # sustained window, and exactly 1 submitted / 1 successful is mandatory. The
    # single-element active array survives the real injection.json JSON round trip
    # (ConvertFrom-Json unwraps it to a scalar) and the real accounting curve gate.
    Reset-StubState
    # AC-03: Smoke stage totals are exact, so the healthy Smoke fixture overrides
    # the shared 8-call defaults down to the single-chain counts.
    $script:resourceOverrides = @{plannerCalls = 1; decisionCalls = 0; finalCalls = 1}
    $smokeLines = @(New-LedgerLine -TurnId 's0' -DoneMs 1200)
    $dirI = New-RunDir -Lines $smokeLines -Seconds 300 -Active @(1)
    $ri = Complete-Good -Dir $dirI -Users 1 -Seconds 300 -Purpose 'Smoke'
    Assert-Equal 'BP06-I smoke submitted' 1 $ri.submitted
    Assert-Equal 'BP06-I smoke successful' 1 $ri.successful
    Assert-Equal 'BP06-I smoke windowSeconds from injection' 1 $ri.windowSeconds
    Assert-Equal 'BP06-I smoke windowTps' 0 $ri.windowTps
    Assert-Equal 'BP06-I smoke tail completion counted' 1 $ri.tailCompleted
    $evI = Get-Content -Raw -LiteralPath $ri.evidencePath | ConvertFrom-Json
    Assert-Equal 'BP06-I smoke declared window preserved' 300 $evI.declaredSeconds
    Assert-True 'BP06-I smoke performance evidence recorded' ($evI.PSObject.Properties['performancePassed'] -ne $null)
    Assert-True 'BP06-I smoke exact stage counts in evidence' (
        $evI.resources.plannerCalls -eq 1 -and $evI.resources.decisionCalls -eq 0 -and
        $evI.resources.finalCalls -eq 1)

    # AC-03: cumulative stage totals above the single chain mean the measured
    # snapshot carries traffic outside this Smoke run, so both must void it.
    Reset-StubState
    $script:resourceOverrides = @{plannerCalls = 2; decisionCalls = 0; finalCalls = 1}
    Assert-Throws 'BP06-I smoke extra planner calls aborts' {
        Complete-Good -Dir (New-RunDir -Lines @(New-LedgerLine -TurnId 's0' -DoneMs 1200) -Seconds 300 -Active @(1)) `
            -Users 1 -Seconds 300 -Purpose 'Smoke'
    }
    Reset-StubState
    $script:resourceOverrides = @{plannerCalls = 1; decisionCalls = 0; finalCalls = 2}
    Assert-Throws 'BP06-I smoke extra final calls aborts' {
        Complete-Good -Dir (New-RunDir -Lines @(New-LedgerLine -TurnId 's0' -DoneMs 1200) -Seconds 300 -Active @(1)) `
            -Users 1 -Seconds 300 -Purpose 'Smoke'
    }

    Reset-StubState
    $dirI5 = New-RunDir -Lines @(
        (New-LedgerLine -TurnId 's1' -DoneMs 300),
        (New-LedgerLine -TurnId 's2' -SubmittedMs ($T0 + 1000) -DoneMs 1300)
    ) -Seconds 60 -Active @(1, 1)
    Assert-Throws 'BP06-I smoke with more than one submitted turn aborts' {
        Complete-Good -Dir $dirI5 -Users 1 -Seconds 60 -Purpose 'Smoke'
    }

    Reset-StubState
    $dirI2 = New-RunDir -Lines @(
        (New-LedgerLine -TurnId 's1' -Outcome 'terminalFailed' -Http 'ERROR' -Sse 'AI_ERROR' -HasContent $false -HttpMs $null -FirstTextMs $null -DoneMs $null)
    ) -Seconds 60 -Active @(1)
    Assert-Throws 'BP06-I smoke without complete chain aborts' {
        Complete-Good -Dir $dirI2 -Users 1 -Seconds 60 -Purpose 'Smoke'
    }
    Reset-StubState
    $dirI3 = New-RunDir -Lines $smokeLines -Seconds 60 -Active @(1, 1, 1)
    Assert-Throws 'BP06-I smoke with more than one user aborts' {
        Complete-Good -Dir $dirI3 -Users 5 -Seconds 60 -Purpose 'Smoke'
    }
    Reset-StubState
    $dirI4 = New-RunDir -Lines $smokeLines -Seconds 60 -Active @(1..300 | ForEach-Object { 1 })
    Assert-Throws 'BP06-I overlong smoke injection aborts' {
        Complete-Good -Dir $dirI4 -Users 1 -Seconds 60 -Purpose 'Smoke'
    }

    # BP06-J Preflight uses the declared sustained window unchanged.
    Reset-StubState
    $dirJ = New-RunDir -Lines @(New-GoodLines) -Seconds 60
    $rj = Complete-Good -Dir $dirJ -Purpose 'Preflight'
    Assert-Equal 'BP06-J preflight window unchanged' 60 $rj.windowSeconds
    $evJ = Get-Content -Raw -LiteralPath $rj.evidencePath | ConvertFrom-Json
    Assert-Equal 'BP06-J preflight purpose' 'Preflight' $evJ.purpose

    # BP06-K failure denominators survive into evidence without blocking settlement.
    Reset-StubState
    $mixedLines = @(
        (New-LedgerLine -TurnId 'm0' -DoneMs 100),
        (New-LedgerLine -TurnId 'm1' -DoneMs 90000),
        (New-LedgerLine -TurnId 'm2' -Outcome 'timedOut' -Sse 'TIMEOUT' -FirstTextMs $null -DoneMs $null),
        (New-LedgerLine -TurnId 'm3' -Outcome 'interrupted' -Http 'ERROR' -Sse 'NOT_OBSERVED' -HasContent $false -HttpMs $null -FirstTextMs $null -DoneMs $null),
        (New-LedgerLine -TurnId 'm4' -DoneMs 200),
        (New-LedgerLine -TurnId 'm5' -Outcome 'terminalFailed' -Http 'ERROR' -Sse 'AI_ERROR' -HasContent $false -FirstTextMs $null -DoneMs $null)
    )
    $dirK = New-RunDir -Lines $mixedLines -Seconds 60 -Active @(1..60 | ForEach-Object { 5 })
    $rk = Complete-Good -Dir $dirK
    Assert-Equal 'BP06-K submitted keeps failures' 6 $rk.submitted
    Assert-Equal 'BP06-K successful only candidates' 3 $rk.successful
    Assert-Equal 'BP06-K tail completion' 1 $rk.tailCompleted
    Assert-True 'BP06-K ratio below 99 percent is performance-failed but settles' (-not $rk.performancePassed)
    $evK = Get-Content -Raw -LiteralPath $rk.evidencePath | ConvertFrom-Json
    Assert-Equal 'BP06-K evidence timedOut column' 1 $evK.timedOut
    Assert-Equal 'BP06-K evidence interrupted column' 1 $evK.interrupted
    # Mirrored database authority: all six rows are durable; only the client
    # terminalFailed row is a delivery failure (the timedOut row is its own bucket).
    Assert-Equal 'BP06-K evidence durableSuccessful' 6 $evK.durableSuccessful
    Assert-Equal 'BP06-K evidence deliveryFailed' 1 $evK.deliveryFailed
    Assert-Equal 'BP06-K evidence performancePassed false' $false $evK.performancePassed

    # BP06-L non-Smoke settlement gates the declared injection curve itself:
    # width drift, a curve shorter than the window, and missing replenishment
    # must all void the run before evidence is written.
    Reset-StubState
    $dirL1 = New-RunDir -Lines @(New-GoodLines) -Seconds 60 -Active @(1..60 | ForEach-Object { 4 })
    Assert-Throws 'BP06-L per-second width below declared users aborts' { Complete-Good -Dir $dirL1 }
    Assert-True 'BP06-L no evidence after width drift' (-not (Test-Path -LiteralPath (Join-Path $dirL1 'evidence.json')))
    Reset-StubState
    $dirL2 = New-RunDir -Lines @(New-GoodLines) -Seconds 60 -Active @(1..30 | ForEach-Object { 5 })
    Assert-Throws 'BP06-L injection curve shorter than declared window aborts' { Complete-Good -Dir $dirL2 }
    Reset-StubState
    $dirL3 = New-RunDir -Lines @(New-GoodLines -DoneMsList @(100, 200, 300, 400, 500)) -Seconds 60
    Assert-Throws 'BP06-L sustained run without replenishment past width aborts' { Complete-Good -Dir $dirL3 }

    # BP06-M P1-B delivery reconciliation: the reconciled payload must report both
    # new integers and keep them inside 0<=deliveryFailed<=terminalFailed and
    # successful+deliveryFailed<=durableSuccessful<=submitted; each escape voids
    # the run before evidence is written. Escape cases below that keep client-matched
    # totals prove the new bounds fire on their own; the mixed-ledger cases exercise
    # bounds over a ledger whose client totals already carry terminal rows.
    $baseCounts = [ordered]@{submitted=8; successful=8; terminalFailed=0; timedOut=0; interrupted=0; finalInFlight=0; deliveryFailed=0; durableSuccessful=8}
    Reset-StubState
    $noDelivery = [ordered]@{}
    foreach ($key in $baseCounts.Keys) { if ($key -cne 'deliveryFailed') { $noDelivery[$key] = $baseCounts[$key] } }
    $script:reconcileCounts = $noDelivery
    Assert-Throws 'BP06-M missing deliveryFailed aborts' { Complete-Good -Dir (New-RunDir -Lines @(New-GoodLines)) }
    Reset-StubState
    $noDurable = [ordered]@{}
    foreach ($key in $baseCounts.Keys) { if ($key -cne 'durableSuccessful') { $noDurable[$key] = $baseCounts[$key] } }
    $script:reconcileCounts = $noDurable
    Assert-Throws 'BP06-M missing durableSuccessful aborts' { Complete-Good -Dir (New-RunDir -Lines @(New-GoodLines)) }
    Reset-StubState
    $script:reconcileCounts = [ordered]@{submitted=8; successful=8; terminalFailed=0; timedOut=0; interrupted=0; finalInFlight=0; deliveryFailed=-1; durableSuccessful=8}
    Assert-Throws 'BP06-M negative deliveryFailed aborts' { Complete-Good -Dir (New-RunDir -Lines @(New-GoodLines)) }
    Reset-StubState
    # Client totals match; only deliveryFailed > terminalFailed escapes, so the
    # new upper bound (not the totals-agreement gate) is what rejects this run.
    $script:reconcileCounts = [ordered]@{submitted=8; successful=8; terminalFailed=0; timedOut=0; interrupted=0; finalInFlight=0; deliveryFailed=1; durableSuccessful=8}
    Assert-Throws 'BP06-M deliveryFailed above terminalFailed aborts' { Complete-Good -Dir (New-RunDir -Lines @(New-GoodLines)) }
    Reset-StubState
    # 6 successful + 2 terminal-fail ledger lines; deliveryFailed==terminalFailed==2
    # is boundary-equal but durableSuccessful=7 escapes below successful+deliveryFailed=8.
    $mixedB = @(New-GoodLines -DoneMsList @(100, 200, 300, 400, 500, 600))
    $mixedB += New-LedgerLine -TurnId 'b6' -Outcome 'terminalFailed' -Http 'ERROR' -Sse 'AI_ERROR' -HasContent $false -HttpMs $null -FirstTextMs $null -DoneMs $T0
    $mixedB += New-LedgerLine -TurnId 'b7' -Outcome 'terminalFailed' -Http 'ERROR' -Sse 'AI_ERROR' -HasContent $false -HttpMs $null -FirstTextMs $null -DoneMs $T0
    $script:reconcileCounts = [ordered]@{submitted=8; successful=6; terminalFailed=2; timedOut=0; interrupted=0; finalInFlight=0; deliveryFailed=2; durableSuccessful=7}
    Assert-Throws 'BP06-M durableSuccessful below successful plus deliveryFailed aborts' { Complete-Good -Dir (New-RunDir -Lines $mixedB) }
    Reset-StubState
    # Same ledger, client-matched totals, durableSuccessful=9 > submitted=8.
    $script:reconcileCounts = [ordered]@{submitted=8; successful=6; terminalFailed=2; timedOut=0; interrupted=0; finalInFlight=0; deliveryFailed=2; durableSuccessful=9}
    Assert-Throws 'BP06-M durableSuccessful above submitted aborts' { Complete-Good -Dir (New-RunDir -Lines $mixedB) }
    Reset-StubState
    $dirM = New-RunDir -Lines @(New-GoodLines)
    Assert-Throws 'BP06-M non-integer durableSuccessful aborts' {
        $script:reconcileCounts = [ordered]@{submitted=8; successful=8; terminalFailed=0; timedOut=0; interrupted=0; finalInFlight=0; deliveryFailed=0; durableSuccessful='eight'}
        Complete-Good -Dir $dirM
    }
    Assert-True 'BP06-M no evidence after bound escapes' (-not (Test-Path -LiteralPath (Join-Path $dirM 'evidence.json')))
    Reset-StubState
    # Boundary pass: deliveryFailed == terminalFailed == 2 and durableSuccessful ==
    # 8 == successful + deliveryFailed settles and lands in evidence.json.
    $script:reconcileCounts = [ordered]@{submitted=8; successful=6; terminalFailed=2; timedOut=0; interrupted=0; finalInFlight=0; deliveryFailed=2; durableSuccessful=8}
    $rM = Complete-Good -Dir (New-RunDir -Lines $mixedB)
    $evM = Get-Content -Raw -LiteralPath $rM.evidencePath | ConvertFrom-Json
    Assert-True 'BP06-M boundary-equal delivery counts settle into evidence' (
        $evM.deliveryFailed -eq 2 -and $evM.durableSuccessful -eq 8)
} finally {
    Remove-Item -LiteralPath $testRoot -Recurse -Force -ErrorAction SilentlyContinue
}

foreach ($failure in $failures) { Write-Output ('FAIL ' + $failure) }
Write-Output ('BP-06 settlement checks passed: ' + $pass + ', failed: ' + $failures.Count)
if ($failures.Count -gt 0) { throw 'Baseline settlement checks failed.' }
