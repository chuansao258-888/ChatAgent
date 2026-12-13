# BP-05 resource/pool evidence accounting. Dot-source this file; Assert-BaselineResources
# is a pure reader over the run directory. The injector owns sampling, drain waiting and
# the performance-threshold verdict; this file only proves the evidence is complete.
# CapacityStubChatModel.CapacityCallMetrics.snapshot() reports cumulative since-start
# counters, so pool.jsonl call/nanos fields must be nondecreasing across samples and the
# run totals are the last snapshot, never a sum of samples.
# Raw files are kept intact: both streams may legitimately begin before injection.startMs
# and the pool stream may continue past the last resource sample, so rows are time-sliced
# to [StartMs,EndMs] before window validation. The raw timestamp stream must still be
# numeric and monotonic, and each sliced stream must cover both window ends within 5s.

$BaselineGapLimitMs = 5000
$BaselineRequiredDrainSamples = 3
$BaselineConfiguredPoolMax = 10
$BaselineMinimumRetentionDays = 1
$BaselineResourceFields = @(
    'timestampMs', 'backendCpuMs', 'logicalProcessors', 'backendWorkingSetBytes',
    'availableMemoryBytes', 'ready', 'unacknowledged', 'permits', 'pendingOutbox'
)
$BaselinePoolFields = @(
    'timestampMs', 'active', 'idle', 'pending', 'max',
    'plannerCalls', 'decisionCalls', 'finalCalls',
    'plannerNanos', 'decisionNanos', 'finalNanos', 'retentionDays'
)
$BaselinePoolCumulativeFields = @(
    'plannerCalls', 'decisionCalls', 'finalCalls',
    'plannerNanos', 'decisionNanos', 'finalNanos'
)

function Get-BaselineNumericField {
    param([object]$Row, [string]$Field, [string]$Label)
    if ($Row -is [System.Collections.IDictionary]) {
        if (-not $Row.Contains($Field)) { throw "$Label is missing field $Field." }
        $value = $Row[$Field]
    } else {
        if (-not @($Row.PSObject.Properties[$Field]).Count) { throw "$Label is missing field $Field." }
        $value = $Row.$Field
    }
    if ($null -eq $value -or $value -is [bool] -or $value -is [string]) {
        throw "$Label field $Field is not numeric."
    }
    if ($value -isnot [int] -and $value -isnot [long] -and
        $value -isnot [double] -and $value -isnot [decimal]) {
        throw "$Label field $Field is not numeric."
    }
    if ($value -is [double] -and
        ([double]::IsNaN([double]$value) -or [double]::IsInfinity([double]$value))) {
        throw "$Label field $Field is not finite."
    }
    return $value
}

function Assert-BaselineIntegralField {
    param([object]$Row, [string]$Field, [string]$Label, [int]$Minimum = [int]::MinValue)
    $value = Get-BaselineNumericField -Row $Row -Field $Field -Label $Label
    if ([double]$value -ne [math]::Floor([double]$value) -or [double]$value -lt $Minimum) {
        throw "$Label field $Field must be an integral value >= $Minimum."
    }
    return [long]$value
}

function Split-BaselineWindowRows {
    # Validates the raw stream before slicing so an order failure outside the window
    # still voids the run, then keeps only rows inside [WindowStartMs,WindowEndMs].
    param([object[]]$Rows, [string]$Label, [long]$WindowStartMs, [long]$WindowEndMs)
    if (@($Rows).Count -eq 0) { throw "$Label contains no samples." }
    $previous = [long]::MinValue
    $timestamps = @()
    foreach ($row in @($Rows)) {
        $timestamp = Assert-BaselineIntegralField -Row $row -Field 'timestampMs' `
            -Label $Label -Minimum 0
        if ($previous -ne [long]::MinValue -and $timestamp -lt $previous) {
            throw "$Label sample timestamps are not monotonic."
        }
        $previous = $timestamp
        $timestamps += $timestamp
    }
    $windowed = @()
    for ($i = 0; $i -lt @($Rows).Count; $i++) {
        if ($timestamps[$i] -ge $WindowStartMs -and $timestamps[$i] -le $WindowEndMs) {
            $windowed += @($Rows)[$i]
        }
    }
    if (@($windowed).Count -eq 0) {
        throw "$Label contains no samples inside the measurement window."
    }
    return $windowed
}

function Get-BaselineSampleSeries {
    # Rows arrive already time-sliced to the window, so the raw order and window-bound
    # checks live in Split-BaselineWindowRows; this proves continuity and edge coverage.
    param([object[]]$Rows, [string]$Label, [long]$WindowStartMs, [long]$WindowEndMs)
    if (@($Rows).Count -eq 0) { throw "$Label contains no samples inside the measurement window." }
    $previous = [long]::MinValue
    $first = $null
    $last = $null
    foreach ($row in @($Rows)) {
        $timestamp = Assert-BaselineIntegralField -Row $row -Field 'timestampMs' `
            -Label $Label -Minimum 0
        if ($previous -ne [long]::MinValue -and $timestamp - $previous -gt $BaselineGapLimitMs) {
            throw "$Label has a sampling gap larger than $BaselineGapLimitMs ms."
        }
        if ($null -eq $first) { $first = $timestamp }
        $last = $timestamp
        $previous = $timestamp
    }
    if ($first - $WindowStartMs -gt $BaselineGapLimitMs) {
        throw "$Label does not cover the start of the measurement window."
    }
    if ($WindowEndMs - $last -gt $BaselineGapLimitMs) {
        throw "$Label does not cover the end of the measurement window."
    }
}

function Get-BaselineRowCollection {
    # ConvertFrom-Json can hand back one nested array (single-element pipeline or a
    # producer that wrapped the document); flatten before validating.
    param([object]$Parsed)
    $rows = @($Parsed)
    while ($rows.Count -eq 1 -and $rows[0] -is [System.Collections.IEnumerable] -and
           $rows[0] -isnot [psobject] -and $rows[0] -isnot [System.Collections.IDictionary]) {
        $rows = @($rows[0])
    }
    return $rows
}

function ConvertFrom-BaselinePoolJsonl {
    param([string]$Path)
    $rows = @()
    foreach ($line in @(Get-Content -LiteralPath $Path)) {
        if ([string]::IsNullOrWhiteSpace($line)) { continue }
        $parsed = $null
        try { $parsed = $line | ConvertFrom-Json } catch { throw "pool.jsonl line is not valid JSON: $line" }
        if ($null -eq $parsed) { throw 'pool.jsonl contains an empty JSON document.' }
        foreach ($row in @(Get-BaselineRowCollection -Parsed $parsed)) { $rows += $row }
    }
    return $rows
}

function Assert-BaselineResources {
    param(
        [Parameter(Mandatory = $true)][string]$RunDir,
        [Parameter(Mandatory = $true)][long]$StartMs,
        [Parameter(Mandatory = $true)][long]$EndMs
    )
    if ($EndMs -le $StartMs) { throw 'Baseline window end must be after its start.' }

    $resourcePath = Join-Path $RunDir 'resources.json'
    $poolPath = Join-Path $RunDir 'pool.jsonl'
    if (-not (Test-Path -LiteralPath $resourcePath)) { throw 'Baseline resources evidence is missing resources.json.' }
    if (-not (Test-Path -LiteralPath $poolPath)) { throw 'Baseline resources evidence is missing pool.jsonl.' }

    $resourceRows = @(Get-BaselineRowCollection -Parsed (Get-Content -Raw -LiteralPath $resourcePath | ConvertFrom-Json))
    $poolRows = @(ConvertFrom-BaselinePoolJsonl -Path $poolPath)

    $resourceRows = @(Split-BaselineWindowRows -Rows $resourceRows -Label 'resources.json' `
        -WindowStartMs $StartMs -WindowEndMs $EndMs)
    $poolRows = @(Split-BaselineWindowRows -Rows $poolRows -Label 'pool.jsonl' `
        -WindowStartMs $StartMs -WindowEndMs $EndMs)

    Get-BaselineSampleSeries -Rows $resourceRows -Label 'resources.json' `
        -WindowStartMs $StartMs -WindowEndMs $EndMs
    Get-BaselineSampleSeries -Rows $poolRows -Label 'pool.jsonl' `
        -WindowStartMs $StartMs -WindowEndMs $EndMs

    $logicalProcessors = 0
    $peakWorkingSet = 0L
    $minAvailableMemory = [long]::MaxValue
    $cpuFirst = $null
    $cpuLast = $null
    foreach ($row in $resourceRows) {
        $label = "resources.json sample at $($row.timestampMs)"
        $logicalProcessors = Assert-BaselineIntegralField -Row $row -Field 'logicalProcessors' -Label $label -Minimum 1
        $workingSet = Assert-BaselineIntegralField -Row $row -Field 'backendWorkingSetBytes' -Label $label -Minimum 0
        $available = Assert-BaselineIntegralField -Row $row -Field 'availableMemoryBytes' -Label $label -Minimum 0
        foreach ($field in @('backendCpuMs', 'ready', 'unacknowledged', 'permits', 'pendingOutbox')) {
            $null = Assert-BaselineIntegralField -Row $row -Field $field -Label $label -Minimum 0
        }
        if ($workingSet -gt $peakWorkingSet) { $peakWorkingSet = $workingSet }
        if ($available -lt $minAvailableMemory) { $minAvailableMemory = $available }
        $cpu = [long](Get-BaselineNumericField -Row $row -Field 'backendCpuMs' -Label $label)
        if ($null -eq $cpuFirst) { $cpuFirst = $cpu }
        $cpuLast = $cpu
    }

    if (@($resourceRows).Count -lt $BaselineRequiredDrainSamples) {
        throw 'resources.json needs at least three samples to prove drain.'
    }
    $tail = @($resourceRows | Select-Object -Last $BaselineRequiredDrainSamples)
    $tailTimestamps = @($tail | ForEach-Object { [long]$_.timestampMs } | Select-Object -Unique)
    if (@($tailTimestamps).Count -ne $BaselineRequiredDrainSamples) {
        throw 'The last three resources.json samples must carry distinct timestamps.'
    }
    foreach ($row in $tail) {
        foreach ($field in @('ready', 'unacknowledged', 'permits', 'pendingOutbox')) {
            $value = [long](Get-BaselineNumericField -Row $row -Field $field -Label 'resources.json sample')
            if ($value -ne 0) {
                throw "Drain evidence requires $field to be zero in the last three resources.json samples."
            }
        }
    }
    $lastResource = $resourceRows[-1]

    $peakActive = 0L
    $peakPending = 0L
    $retentionDays = $null
    $lastPool = $null
    $previousCumulative = @{}
    $plannerCalls = 0L
    $decisionCalls = 0L
    $finalCalls = 0L
    $plannerNanos = 0L
    $decisionNanos = 0L
    $finalNanos = 0L
    foreach ($row in $poolRows) {
        $label = "pool.jsonl sample at $($row.timestampMs)"
        $max = Assert-BaselineIntegralField -Row $row -Field 'max' -Label $label -Minimum 1
        if ($max -ne $BaselineConfiguredPoolMax) {
            throw "pool.jsonl max must equal the B0 configured pool size $BaselineConfiguredPoolMax."
        }
        $retention = Assert-BaselineIntegralField -Row $row -Field 'retentionDays' -Label $label -Minimum $BaselineMinimumRetentionDays
        if ($null -eq $retentionDays) { $retentionDays = $retention }
        elseif ($retention -ne $retentionDays) { throw 'pool.jsonl retentionDays changes across the run.' }
        $active = Assert-BaselineIntegralField -Row $row -Field 'active' -Label $label -Minimum 0
        $idle = Assert-BaselineIntegralField -Row $row -Field 'idle' -Label $label -Minimum 0
        $pending = Assert-BaselineIntegralField -Row $row -Field 'pending' -Label $label -Minimum 0
        if ($active -gt $peakActive) { $peakActive = $active }
        if ($pending -gt $peakPending) { $peakPending = $pending }
        # Cumulative since-start snapshots: each field must be >= its previous sample and
        # the run total is the last snapshot, so never accumulate samples with +=.
        $sampleValues = @{}
        foreach ($field in $BaselinePoolCumulativeFields) {
            $value = Assert-BaselineIntegralField -Row $row -Field $field -Label $label -Minimum 0
            if ($previousCumulative.ContainsKey($field) -and $value -lt $previousCumulative[$field]) {
                throw "pool.jsonl field $field decreases across samples ($value after $($previousCumulative[$field])); cumulative metrics snapshots must be nondecreasing."
            }
            $sampleValues[$field] = $value
        }
        foreach ($field in $BaselinePoolCumulativeFields) { $previousCumulative[$field] = $sampleValues[$field] }
        $plannerCalls = $sampleValues['plannerCalls']
        $decisionCalls = $sampleValues['decisionCalls']
        $finalCalls = $sampleValues['finalCalls']
        $plannerNanos = $sampleValues['plannerNanos']
        $decisionNanos = $sampleValues['decisionNanos']
        $finalNanos = $sampleValues['finalNanos']
        $lastPool = $row
    }
    if ($null -eq $retentionDays) { throw 'pool.jsonl does not report an effective retention window.' }
    $retentionCoversRun = ($retentionDays * 86400000L) -ge ($EndMs - $StartMs)

    return [pscustomobject]@{
        windowStartMs          = $StartMs
        windowEndMs            = $EndMs
        windowSpanMs           = $EndMs - $StartMs
        resourceSampleCount    = @($resourceRows).Count
        poolSampleCount        = @($poolRows).Count
        resourceFirstTimestampMs = [long]$resourceRows[0].timestampMs
        resourceLastTimestampMs  = [long]$resourceRows[-1].timestampMs
        poolFirstTimestampMs     = [long]$poolRows[0].timestampMs
        poolLastTimestampMs      = [long]$poolRows[-1].timestampMs
        logicalProcessors        = $logicalProcessors
        backendCpuMs             = $cpuLast - $cpuFirst
        backendCpuMsPerSecond    = if (($EndMs - $StartMs) -gt 0L) { [math]::Round((1000.0 * ($cpuLast - $cpuFirst)) / ($EndMs - $StartMs), 3) } else { 0.0 }
        peakBackendWorkingSetBytes = $peakWorkingSet
        minAvailableMemoryBytes    = $minAvailableMemory
        finalReady                 = [long]$lastResource.ready
        finalUnacknowledged        = [long]$lastResource.unacknowledged
        finalPermits               = [long]$lastResource.permits
        finalPendingOutbox         = [long]$lastResource.pendingOutbox
        drained                    = $true
        hikariMaximumPoolSize      = $BaselineConfiguredPoolMax
        poolPeakActive             = $peakActive
        poolPeakPending            = $peakPending
        poolLastActive             = [long]$lastPool.active
        poolLastIdle               = [long]$lastPool.idle
        poolLastPending            = [long]$lastPool.pending
        plannerCalls               = $plannerCalls
        decisionCalls              = $decisionCalls
        finalCalls                 = $finalCalls
        plannerNanos               = $plannerNanos
        decisionNanos              = $decisionNanos
        finalNanos                 = $finalNanos
        retentionDays              = $retentionDays
        retentionCoversRun         = $retentionCoversRun
    }
}
