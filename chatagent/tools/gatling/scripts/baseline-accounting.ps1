# BP-05 baseline accounting (pure offline reconciliation of one run directory).
# Joins turn-ledger.jsonl against injection.json and reports window throughput,
# tail completions, nearest-rank percentiles and the performance verdict.
# Evidence corruption always aborts with a thrown error so a broken run stays
# separate from a valid run that merely failed a performance gate.
# Windows PowerShell 5.1. No services, secrets, network or Maven access.

function Get-BaselineProperty {
    param([object]$Object, [string]$Name)
    $property = $Object.PSObject.Properties[$Name]
    if ($null -eq $property) {
        throw "Baseline evidence is corrupt: missing property '$Name'."
    }
    return $property.Value
}

function ConvertTo-BaselineNumber {
    param([object]$Value, [string]$Name, [switch]$AllowNull)
    if ($null -eq $Value) {
        if ($AllowNull) { return $null }
        throw "Baseline evidence is corrupt: '$Name' must be a JSON number."
    }
    $isNumber = ($Value -is [int]) -or ($Value -is [long]) -or ($Value -is [double]) -or ($Value -is [decimal])
    if ($Value -is [bool] -or -not $isNumber) {
        throw "Baseline evidence is corrupt: '$Name' must be a JSON number, not '$Value'."
    }
    return [double]$Value
}

function ConvertTo-BaselineInteger {
    param([object]$Value, [string]$Name, [switch]$AllowNull)
    $number = ConvertTo-BaselineNumber -Value $Value -Name $Name -AllowNull:$AllowNull
    if ($null -eq $number) { return $null }
    if (($number % 1) -ne 0) { throw "Baseline evidence is corrupt: '$Name' must be a whole number." }
    return [long]$number
}

function ConvertTo-BaselineText {
    param([object]$Value, [string]$Name)
    if ($null -eq $Value -or $Value -isnot [string] -or ([string]$Value).Trim().Length -eq 0) {
        throw "Baseline evidence is corrupt: '$Name' must be a non-empty string."
    }
    return [string]$Value
}

function Get-BaselineNearestRank {
    param([System.Collections.Generic.List[double]]$Values, [int]$Percentile)
    if ($Values.Count -eq 0) { return $null }
    $sorted = @($Values | Sort-Object)
    $rank = [int][math]::Ceiling(($Percentile / 100.0) * $sorted.Count)
    if ($rank -lt 1) { $rank = 1 }
    return $sorted[$rank - 1]
}

function Get-BaselinePercentileSet {
    param([System.Collections.Generic.List[double]]$Values)
    if ($Values.Count -eq 0) { return $null }
    return [pscustomobject]@{
        p50 = Get-BaselineNearestRank -Values $Values -Percentile 50
        p95 = Get-BaselineNearestRank -Values $Values -Percentile 95
        p99 = Get-BaselineNearestRank -Values $Values -Percentile 99
    }
}

# BP-05 / AC-05 (BP-B03): the recorded per-second peak curve must equal the
# closed constant-concurrency workload: exactly Users active in each of exactly
# Seconds seconds, injection still running at the end (lastMs inside the final
# 30 seconds, scheduler tail tolerated up to 1 second past the window) and a
# sustained run must have re-entered more users than the declared width.
# The 1-user/1-second Smoke run is single-turn and exempt from the sustained
# rules (BP-D07). Callers pass the parsed injection.json object when they
# already hold it; otherwise it loads from RunDir.
function Assert-BaselineInjectionCurve {
    param(
        [string]$RunDir,
        [object]$Injection,
        [Parameter(Mandatory = $true)][int]$Users,
        [Parameter(Mandatory = $true)][int]$Seconds
    )
    if ($Users -lt 1) { throw 'Baseline accounting needs a positive closed-workload width.' }
    if ($Seconds -lt 1) { throw 'Baseline accounting needs a positive window length in seconds.' }
    if ($null -eq $Injection) {
        if ([string]::IsNullOrWhiteSpace($RunDir) -or -not (Test-Path -LiteralPath $RunDir -PathType Leaf)) {
            throw 'Baseline evidence is corrupt: injection.json is missing.'
        }
        try {
            $Injection = Get-Content -Raw -LiteralPath $RunDir | ConvertFrom-Json
        } catch {
            throw "Baseline evidence is corrupt: injection.json is not valid JSON ($_)".Replace("`r`n", ' ')
        }
    }
    $startMs = ConvertTo-BaselineInteger (Get-BaselineProperty $Injection 'startMs') 'injection startMs'
    $lastMs = ConvertTo-BaselineInteger (Get-BaselineProperty $Injection 'lastMs') 'injection lastMs'
    $entered = ConvertTo-BaselineInteger (Get-BaselineProperty $Injection 'entered') 'injection entered'
    if ($lastMs -lt $startMs) {
        throw 'Baseline evidence is corrupt: injection timestamps or counters are negative or out of order.'
    }

    $isSmoke = ($Users -eq 1 -and $Seconds -eq 1)
    if ($isSmoke) {
        # Single-turn smoke: CapacityLedger records only that one second and
        # never re-enters a user, so only the width floor and peak cell apply.
        if ($entered -lt 1) { throw 'Baseline evidence is corrupt: the smoke injection entered no virtual user.' }
    } else {
        if ($entered -le $Users) {
            throw "Baseline evidence is corrupt: sustained closed workload entered $entered virtual users, expected more than the $Users-user width."
        }
    }

    $activeRaw = Get-BaselineProperty $Injection 'active'
    if ($activeRaw -is [string]) {
        throw 'Baseline evidence is corrupt: injection active must be a per-second integer array.'
    }
    # A single-element JSON array can unwrap to a scalar integer in Windows
    # PowerShell; that is the accepted smoke peak cell, not a corruption.
    $isScalarNumber = ($activeRaw -is [int]) -or ($activeRaw -is [long]) -or ($activeRaw -is [double]) -or ($activeRaw -is [decimal])
    if (-not $isScalarNumber -and $activeRaw -isnot [System.Collections.IEnumerable]) {
        throw 'Baseline evidence is corrupt: injection active must be a per-second integer array.'
    }
    $active = @($activeRaw)
    if ($active.Count -ne $Seconds) {
        throw "Baseline evidence is corrupt: injection active covers $($active.Count) seconds, expected exactly $Seconds."
    }
    for ($second = 0; $second -lt $Seconds; $second++) {
        $cell = ConvertTo-BaselineInteger $active[$second] "injection active second $second"
        if ($cell -ne $Users) {
            throw "Baseline evidence is corrupt: injection active second $second is $cell, expected exactly $Users closed users."
        }
    }

    $endMs = $startMs + ([long]$Seconds * 1000)
    if ($lastMs -gt ($endMs + 1000)) {
        throw 'Baseline evidence is corrupt: injection lastMs is more than one second past the declared window end.'
    }
    if (-not $isSmoke) {
        $finalFloorMs = $endMs - ([long][math]::Min(30, $Seconds) * 1000)
        if ($lastMs -lt $finalFloorMs) {
            throw 'Baseline evidence is corrupt: sustained injection stopped entering users before the final 30 seconds of the declared window.'
        }
    }
}

function Get-BaselineAccounting {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory = $true)][string]$RunDir,
        [int]$Seconds = 60,
        [int]$Users = 5,
        [double]$KoPercent = 0
    )
    if ($Seconds -lt 1) { throw 'Baseline accounting needs a positive window length in seconds.' }
    if ($Users -lt 1) { throw 'Baseline accounting needs a positive closed-workload width.' }
    if ($KoPercent -lt 0 -or $KoPercent -gt 100) { throw 'Baseline accounting needs KO percent inside [0, 100].' }
    if (-not (Test-Path -LiteralPath $RunDir -PathType Container)) {
        throw "Baseline evidence is corrupt: run directory '$RunDir' is missing."
    }

    $ledgerPath = Join-Path $RunDir 'turn-ledger.jsonl'
    $injectionPath = Join-Path $RunDir 'injection.json'
    if (-not (Test-Path -LiteralPath $ledgerPath -PathType Leaf)) {
        throw 'Baseline evidence is corrupt: turn-ledger.jsonl is missing.'
    }
    if (-not (Test-Path -LiteralPath $injectionPath -PathType Leaf)) {
        throw 'Baseline evidence is corrupt: injection.json is missing.'
    }

    try {
        $injection = Get-Content -Raw -LiteralPath $injectionPath | ConvertFrom-Json
    } catch {
        throw "Baseline evidence is corrupt: injection.json is not valid JSON ($_)".Replace("`r`n", ' ')
    }

    $startMs = ConvertTo-BaselineInteger (Get-BaselineProperty $injection 'startMs') 'injection startMs'
    $lastMs = ConvertTo-BaselineInteger (Get-BaselineProperty $injection 'lastMs') 'injection lastMs'
    $entered = ConvertTo-BaselineInteger (Get-BaselineProperty $injection 'entered') 'injection entered'
    $setupFailed = ConvertTo-BaselineInteger (Get-BaselineProperty $injection 'setupFailed') 'injection setupFailed'
    $injectionSubmitted = ConvertTo-BaselineInteger (Get-BaselineProperty $injection 'submitted') 'injection submitted'
    if ($startMs -lt 0 -or $lastMs -lt $startMs -or $entered -lt 0 -or $setupFailed -lt 0 -or $injectionSubmitted -lt 0) {
        throw 'Baseline evidence is corrupt: injection timestamps or counters are negative or out of order.'
    }
    if ($entered -lt ($injectionSubmitted + $setupFailed)) {
        throw 'Baseline evidence is corrupt: injection entered is below submitted plus setupFailed.'
    }
    if ($entered -lt $Users) {
        throw "Baseline evidence is corrupt: only $entered virtual users entered, expected at least $Users."
    }
    Assert-BaselineInjectionCurve -Injection $injection -Users $Users -Seconds $Seconds

    $knownOutcomes = @('successful', 'terminalFailed', 'timedOut', 'interrupted', 'finalInFlight')
    $outcomeCounts = @{}
    foreach ($known in $knownOutcomes) { $outcomeCounts[$known] = 0 }
    $seenKeys = @{}
    $httpSamples = [System.Collections.Generic.List[double]]::new()
    $firstTextSamples = [System.Collections.Generic.List[double]]::new()
    $doneSamples = [System.Collections.Generic.List[double]]::new()
    $doneOffsets = [System.Collections.Generic.List[long]]::new()

    $lineNo = 0
    foreach ($line in @(Get-Content -LiteralPath $ledgerPath)) {
        $lineNo++
        if ([string]::IsNullOrWhiteSpace($line)) { continue }
        $row = $null
        try {
            $row = $line | ConvertFrom-Json
        } catch {
            throw "Baseline evidence is corrupt: turn-ledger.jsonl line $lineNo is not valid JSON."
        }
        $sessionId = ConvertTo-BaselineText (Get-BaselineProperty $row 'sessionId') "line $lineNo sessionId"
        $turnId = ConvertTo-BaselineText (Get-BaselineProperty $row 'turnId') "line $lineNo turnId"
        $username = ConvertTo-BaselineText (Get-BaselineProperty $row 'username') "line $lineNo username"
        $submittedMs = ConvertTo-BaselineInteger (Get-BaselineProperty $row 'submittedMs') "line $lineNo submittedMs"
        $http = ConvertTo-BaselineText (Get-BaselineProperty $row 'http') "line $lineNo http"
        $sse = ConvertTo-BaselineText (Get-BaselineProperty $row 'sse') "line $lineNo sse"
        $outcome = ConvertTo-BaselineText (Get-BaselineProperty $row 'outcome') "line $lineNo outcome"
        $hasContentValue = Get-BaselineProperty $row 'hasContent'
        if ($hasContentValue -isnot [bool]) { throw "Baseline evidence is corrupt: line $lineNo hasContent must be a JSON boolean." }
        $httpMs = ConvertTo-BaselineInteger (Get-BaselineProperty $row 'httpMs') "line $lineNo httpMs" -AllowNull
        $firstTextMs = ConvertTo-BaselineInteger (Get-BaselineProperty $row 'firstTextMs') "line $lineNo firstTextMs" -AllowNull
        $doneMs = ConvertTo-BaselineInteger (Get-BaselineProperty $row 'doneMs') "line $lineNo doneMs" -AllowNull

        if ($http -ne 'OK' -and $http -ne 'ERROR') { throw "Baseline evidence is corrupt: line $lineNo http '$http' is not OK or ERROR." }
        if ($knownOutcomes -notcontains $outcome) { throw "Baseline evidence is corrupt: line $lineNo outcome '$outcome' is not a terminal class." }
        if ($submittedMs -lt $startMs) {
            throw "Baseline evidence is corrupt: line $lineNo submitted before the injection window start."
        }
        foreach ($timing in @($httpMs, $firstTextMs, $doneMs)) {
            if ($null -ne $timing -and $timing -lt 0) { throw "Baseline evidence is corrupt: line $lineNo has a negative relative timing." }
        }
        $key = $sessionId + '|' + $turnId
        if ($seenKeys.ContainsKey($key)) { throw "Baseline evidence is corrupt: line $lineNo re-settles turn '$key'." }
        $seenKeys[$key] = $true

        if ($outcome -eq 'successful') {
            if ($http -ne 'OK' -or $sse -ne 'SUCCESS' -or -not $hasContentValue -or
                $null -eq $httpMs -or $null -eq $firstTextMs -or $null -eq $doneMs) {
                throw "Baseline evidence is corrupt: line $lineNo claims success without a complete observed turn."
            }
            $httpSamples.Add([double]$httpMs)
            $firstTextSamples.Add([double]$firstTextMs)
            $doneSamples.Add([double]$doneMs)
            $doneOffset = ($submittedMs - $startMs) + $doneMs
            if ($doneOffset -lt 0) { throw "Baseline evidence is corrupt: line $lineNo completed before the injection window start." }
            $doneOffsets.Add($doneOffset)
        }
        $outcomeCounts[$outcome] = $outcomeCounts[$outcome] + 1
    }

    $successful = $outcomeCounts['successful']
    $submitted = $successful + $outcomeCounts['terminalFailed'] + $outcomeCounts['timedOut'] +
                 $outcomeCounts['interrupted'] + $outcomeCounts['finalInFlight']
    if ($submitted -eq 0) { throw 'Baseline evidence is corrupt: the turn ledger contains no submitted turn.' }
    if ($injectionSubmitted -ne $submitted) {
        throw "Baseline evidence is corrupt: injection submitted $injectionSubmitted differs from $submitted ledger turns."
    }

    $windowEnd = [long]$Seconds * 1000
    $windowCompleted = 0
    $tailCompleted = 0
    foreach ($offset in $doneOffsets) {
        if ($offset -lt $windowEnd) { $windowCompleted++ } else { $tailCompleted++ }
    }

    $percentiles = [pscustomobject]@{
        http      = Get-BaselinePercentileSet $httpSamples
        firstText = Get-BaselinePercentileSet $firstTextSamples
        done      = Get-BaselinePercentileSet $doneSamples
    }
    $completionRatio = [double]$successful / [double]$submitted
    $doneP95 = if ($null -ne $percentiles.done) { $percentiles.done.p95 } else { $null }

    # BP-05 gates: success ratio below 99%, done-P95 above 3000 ms, or KO at or
    # above 1% mark the run performance-failed while it stays publishable data.
    $performancePassed = ($completionRatio -ge 0.99) -and ($null -ne $doneP95) -and ($doneP95 -le 3000) -and ($KoPercent -lt 1)

    return [pscustomobject]@{
        successful        = $successful
        submitted         = $submitted
        windowTps         = [double]$windowCompleted / [double]$Seconds
        tailCompleted     = $tailCompleted
        performancePassed = [bool]$performancePassed
        others            = [pscustomobject]@{
            terminalFailed = $outcomeCounts['terminalFailed']
            timedOut       = $outcomeCounts['timedOut']
            interrupted    = $outcomeCounts['interrupted']
            finalInFlight  = $outcomeCounts['finalInFlight']
        }
        completionRatio   = $completionRatio
        koPercent         = $KoPercent
        setupFailed       = $setupFailed
        entered           = $entered
        windowStartMs     = $startMs
        windowEndMs       = $startMs + $windowEnd
        percentiles       = $percentiles
    }
}
