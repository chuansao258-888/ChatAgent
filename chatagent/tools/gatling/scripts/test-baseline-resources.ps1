# BP-05 offline resource/pool accounting contract. It never starts the backend,
# the injector or any service: it writes synthetic resources.json and pool.jsonl
# fixtures into a temporary run directory and asserts every validity rule of
# Assert-BaselineResources, plus the summary fields the baseline report consumes.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'baseline-resources.ps1')

$pass = 0
$failures = [System.Collections.Generic.List[string]]::new()

function Assert-Throws([string]$Name, [scriptblock]$Body) {
    $threw = $false
    try { & $Body | Out-Null } catch { $threw = $true }
    if ($threw) { $script:pass++ } else { $script:failures.Add("expected abort: $Name") }
}

function Assert-True([string]$Name, [bool]$Condition) {
    if ($Condition) { $script:pass++ } else { $script:failures.Add("expected pass: $Name") }
}

function New-ResourceRow {
    param([long]$Ts, [long]$Cpu = 10000, [bool]$Busy = $false)
    $ready = 0; $unack = 0; $permits = 0; $outbox = 0
    if ($Busy) { $ready = 2; $unack = 1; $permits = 3; $outbox = 4 }
    [pscustomobject]@{
        timestampMs            = $Ts
        backendCpuMs           = $Cpu
        logicalProcessors      = 8
        backendWorkingSetBytes = 536870912
        availableMemoryBytes   = 8589934592
        ready                  = $ready
        unacknowledged         = $unack
        permits                = $permits
        pendingOutbox          = $outbox
    }
}

function New-PoolRow {
    param(
        [long]$Ts, [int]$Max = 10, [int]$RetentionDays = 7, [switch]$OmitRetention,
        [long]$PlannerCalls = 1, [long]$DecisionCalls = 1, [long]$FinalCalls = 1,
        [long]$PlannerNanos = 1000000, [long]$DecisionNanos = 2000000, [long]$FinalNanos = 3000000
    )
    $row = [ordered]@{
        timestampMs   = $Ts
        active        = 3
        idle          = 7
        pending       = 0
        max           = $Max
        plannerCalls  = $PlannerCalls
        decisionCalls = $DecisionCalls
        finalCalls    = $FinalCalls
        plannerNanos  = $PlannerNanos
        decisionNanos = $DecisionNanos
        finalNanos    = $FinalNanos
    }
    if (-not $OmitRetention) { $row['retentionDays'] = $RetentionDays }
    [pscustomobject]$row
}

function Edit-BaselineRowsField {
    param([object[]]$Rows, [string]$Field, $Value)
    $edited = @()
    foreach ($row in $Rows) {
        $copy = [ordered]@{}
        foreach ($property in $row.PSObject.Properties) { $copy[$property.Name] = $property.Value }
        $copy[$Field] = $Value
        $edited += [pscustomobject]$copy
    }
    return $edited
}

function Remove-BaselineRowsField {
    param([object[]]$Rows, [string]$Field)
    $edited = @()
    foreach ($row in $Rows) {
        $copy = [ordered]@{}
        foreach ($property in $row.PSObject.Properties) {
            if ($property.Name -ne $Field) { $copy[$property.Name] = $property.Value }
        }
        $edited += [pscustomobject]$copy
    }
    return $edited
}

function New-BaselineFixture {
    param([object[]]$ResourceRows, [object[]]$PoolRows, [string]$Dir)
    ConvertTo-Json -InputObject @($ResourceRows) -Depth 4 -Compress |
        Set-Content -LiteralPath (Join-Path $Dir 'resources.json') -Encoding UTF8
    $poolLines = @($PoolRows | ForEach-Object { ConvertTo-Json -InputObject $_ -Depth 4 -Compress })
    if ($poolLines.Count -eq 0) { $poolLines = @('') }
    $poolLines | Set-Content -LiteralPath (Join-Path $Dir 'pool.jsonl') -Encoding UTF8
}

function Get-GoodResourceRows {
    param([long]$Base, [long]$FromOffsetMs = 1000, [long]$ToOffsetMs = 60000, [long]$StepMs = 1000)
    $rows = @()
    for ($offset = $FromOffsetMs; $offset -le $ToOffsetMs; $offset += $StepMs) {
        # Only the final three samples must be drained, whatever the sampling step is.
        $busy = $offset -lt ($ToOffsetMs - (3 * $StepMs))
        $rows += (New-ResourceRow -Ts ($Base + $offset) -Cpu (10000 + $offset) -Busy $busy)
    }
    return $rows
}

function Get-GoodPoolRows {
    param([long]$Base, [long]$FromOffsetMs = 0, [long]$ToOffsetMs = 60000, [long]$StepMs = 1000)
    $rows = @()
    $index = 0
    for ($offset = $FromOffsetMs; $offset -le $ToOffsetMs; $offset += $StepMs) {
        # The stub metrics snapshot is cumulative since start, so a healthy run's
        # counters rise sample over sample. Distinct multipliers keep the last
        # snapshot distinguishable from any per-sample sum.
        $rows += (New-PoolRow -Ts ($Base + $offset) `
            -PlannerCalls (1 + 2 * $index) -DecisionCalls (3 + $index) -FinalCalls (5 * $index) `
            -PlannerNanos (1100000 + 100000 * $index) -DecisionNanos (2200000 + 200000 * $index) `
            -FinalNanos (3300000 + 300000 * $index))
        $index += 1
    }
    return $rows
}

$base = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
$windowStart = $base
$windowEnd = $base + 60000
$goodResources = Get-GoodResourceRows $base
$goodPool = Get-GoodPoolRows $base

$tmp = Join-Path $env:TEMP ('chatagent-baseline-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $tmp | Out-Null
try {
    $runDir = Join-Path $tmp 'good'
    New-Item -ItemType Directory -Path $runDir | Out-Null
    New-BaselineFixture -ResourceRows $goodResources -PoolRows $goodPool -Dir $runDir

    $summary = Assert-BaselineResources -RunDir $runDir -StartMs $windowStart -EndMs $windowEnd
    Assert-True 'valid window returns a summary object' ($null -ne $summary)
    Assert-True 'summary reports sample counts' ($summary.resourceSampleCount -eq 60 -and $summary.poolSampleCount -eq 61)
    Assert-True 'summary reports window and coverage' (
        $summary.windowStartMs -eq $windowStart -and $summary.windowEndMs -eq $windowEnd -and
        $summary.resourceFirstTimestampMs -eq ($base + 1000) -and $summary.resourceLastTimestampMs -eq $windowEnd -and
        $summary.poolFirstTimestampMs -eq $base -and $summary.poolLastTimestampMs -eq $windowEnd)
    Assert-True 'summary reports logical processors and cumulative cpu delta' (
        $summary.logicalProcessors -eq 8 -and $summary.backendCpuMs -eq 59000 -and
        [math]::Abs($summary.backendCpuMsPerSecond - 983.333) -lt 0.001)
    Assert-True 'summary reports memory peaks' (
        $summary.peakBackendWorkingSetBytes -eq 536870912 -and $summary.minAvailableMemoryBytes -eq 8589934592)
    Assert-True 'summary reports drained tail as zeros' (
        $summary.drained -and $summary.finalReady -eq 0 -and $summary.finalUnacknowledged -eq 0 -and
        $summary.finalPermits -eq 0 -and $summary.finalPendingOutbox -eq 0)
    Assert-True 'summary reports pool aggregates' (
        $summary.hikariMaximumPoolSize -eq 10 -and $summary.poolPeakActive -eq 3 -and
        $summary.poolLastActive -eq 3 -and $summary.poolLastIdle -eq 7 -and $summary.poolLastPending -eq 0)
    Assert-True 'summary reports the last cumulative call and nanos snapshot' (
        $summary.plannerCalls -eq 121 -and $summary.decisionCalls -eq 63 -and $summary.finalCalls -eq 300 -and
        $summary.plannerNanos -eq 7100000L -and $summary.decisionNanos -eq 14200000L -and $summary.finalNanos -eq 21300000L)
    Assert-True 'summary reports retention and its run coverage' (
        $summary.retentionDays -eq 7 -and $summary.retentionCoversRun)

    # File-level preconditions.
    $emptyDir = Join-Path $tmp 'empty'
    New-Item -ItemType Directory -Path $emptyDir | Out-Null
    Assert-Throws 'missing resources.json aborts' { Assert-BaselineResources -RunDir $emptyDir -StartMs $windowStart -EndMs $windowEnd }
    New-BaselineFixture -ResourceRows $goodResources -PoolRows @() -Dir $emptyDir
    Remove-Item -LiteralPath (Join-Path $emptyDir 'pool.jsonl')
    Assert-Throws 'missing pool.jsonl aborts' { Assert-BaselineResources -RunDir $emptyDir -StartMs $windowStart -EndMs $windowEnd }
    Assert-Throws 'inverted window aborts' { Assert-BaselineResources -RunDir $runDir -StartMs $windowEnd -EndMs $windowStart }

    New-Item -ItemType Directory -Path (Join-Path $tmp 'nores') | Out-Null
    New-BaselineFixture -ResourceRows @() -PoolRows $goodPool -Dir (Join-Path $tmp 'nores')
    Assert-Throws 'empty resources array aborts' { Assert-BaselineResources -RunDir (Join-Path $tmp 'nores') -StartMs $windowStart -EndMs $windowEnd }
    New-Item -ItemType Directory -Path (Join-Path $tmp 'nopool') | Out-Null
    New-BaselineFixture -ResourceRows $goodResources -PoolRows @() -Dir (Join-Path $tmp 'nopool')
    Assert-Throws 'empty pool.jsonl aborts' { Assert-BaselineResources -RunDir (Join-Path $tmp 'nopool') -StartMs $windowStart -EndMs $windowEnd }
    Set-Content -LiteralPath (Join-Path $tmp 'nopool\pool.jsonl') -Value '{"timestampMs":1 broken'
    Assert-Throws 'malformed pool.jsonl line aborts' { Assert-BaselineResources -RunDir (Join-Path $tmp 'nopool') -StartMs $windowStart -EndMs $windowEnd }

    # Coverage and gap rules (BP-05: missing data or a >5s hole voids the run).
    $boundaryResources = @(Get-GoodResourceRows $base 5000 60000)
    New-Item -ItemType Directory -Path (Join-Path $tmp 'gap-ok') | Out-Null
    New-BaselineFixture -ResourceRows $boundaryResources -PoolRows $goodPool -Dir (Join-Path $tmp 'gap-ok')
    $boundary = $null
    $boundaryOk = $true
    try { $boundary = Assert-BaselineResources -RunDir (Join-Path $tmp 'gap-ok') -StartMs $windowStart -EndMs $windowEnd } catch { $boundaryOk = $false }
    Assert-True 'exactly 5000 ms edge gap and window-start coverage passes' ($boundaryOk -and $boundary.resourceSampleCount -eq 56)

    Assert-Throws 'resources gap larger than 5s aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'gap-bad') | Out-Null
        New-BaselineFixture -ResourceRows @(Get-GoodResourceRows $base 6000 60000) -PoolRows $goodPool -Dir (Join-Path $tmp 'gap-bad')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'gap-bad') -StartMs $windowStart -EndMs $windowEnd
    }
    Assert-Throws 'resources hole larger than 5s aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'hole') | Out-Null
        $drop = @($base + 29000, $base + 30000, $base + 31000)
        $rows = @(Get-GoodResourceRows $base | Where-Object { $_.timestampMs -notin $drop })
        New-BaselineFixture -ResourceRows $rows -PoolRows $goodPool -Dir (Join-Path $tmp 'hole')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'hole') -StartMs $windowStart -EndMs $windowEnd
    }
    Assert-Throws 'missing end-of-window coverage aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'tailgap') | Out-Null
        New-BaselineFixture -ResourceRows @(Get-GoodResourceRows $base 1000 54000) -PoolRows $goodPool -Dir (Join-Path $tmp 'tailgap')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'tailgap') -StartMs $windowStart -EndMs $windowEnd
    }
    Assert-Throws 'pool hole aborts even when resources are healthy' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'poolhole') | Out-Null
        $drop = @($base + 29000, $base + 30000, $base + 31000)
        $pool = @($goodPool | Where-Object { $_.timestampMs -notin $drop })
        New-BaselineFixture -ResourceRows $goodResources -PoolRows $pool -Dir (Join-Path $tmp 'poolhole')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'poolhole') -StartMs $windowStart -EndMs $windowEnd
    }
    # Live-smoke shape: raw rows outside [StartMs,EndMs] are time-sliced, not corruption.
    New-Item -ItemType Directory -Path (Join-Path $tmp 'pool-ends') | Out-Null
    New-BaselineFixture -ResourceRows $goodResources -PoolRows @(Get-GoodPoolRows $base -30000 70000) -Dir (Join-Path $tmp 'pool-ends')
    $poolEnds = $null
    try { $poolEnds = Assert-BaselineResources -RunDir (Join-Path $tmp 'pool-ends') -StartMs $windowStart -EndMs $windowEnd } catch { }
    Assert-True 'pool samples before and after the window are sliced and both ends stay covered' (
        $null -ne $poolEnds -and $poolEnds.poolFirstTimestampMs -ge $windowStart -and
        $poolEnds.poolLastTimestampMs -le $windowEnd -and $windowEnd - $poolEnds.poolLastTimestampMs -le 5000)
    New-Item -ItemType Directory -Path (Join-Path $tmp 'poolstart-ok') | Out-Null
    New-BaselineFixture -ResourceRows $goodResources -PoolRows @(Get-GoodPoolRows $base 5000 60000) -Dir (Join-Path $tmp 'poolstart-ok')
    $poolStartOk = $true
    $poolStart = $null
    try { $poolStart = Assert-BaselineResources -RunDir (Join-Path $tmp 'poolstart-ok') -StartMs $windowStart -EndMs $windowEnd } catch { $poolStartOk = $false }
    Assert-True 'exactly 5000 ms pool start edge gap passes' ($poolStartOk -and $poolStart.poolSampleCount -eq 56)
    Assert-Throws 'pool not covering window start within 5s aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'poolstart') | Out-Null
        New-BaselineFixture -ResourceRows $goodResources -PoolRows @(Get-GoodPoolRows $base 50000 60000) -Dir (Join-Path $tmp 'poolstart')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'poolstart') -StartMs $windowStart -EndMs $windowEnd
    }

    Assert-Throws 'non-monotonic sample order aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'order') | Out-Null
        $rows = @(Get-GoodResourceRows $base)
        $rows = @(Edit-BaselineRowsField -Rows @($rows[0..9]) -Field 'timestampMs' -Value ($rows[9].timestampMs + 20000)) + $rows[10..($rows.Count - 1)]
        New-BaselineFixture -ResourceRows $rows -PoolRows $goodPool -Dir (Join-Path $tmp 'order')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'order') -StartMs $windowStart -EndMs $windowEnd
    }
    Assert-Throws 'raw order failure on a row outside the window still aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'order-outside') | Out-Null
        $rows = @(Get-GoodResourceRows $base)
        $rows = @(Edit-BaselineRowsField -Rows @($rows[0]) -Field 'timestampMs' -Value ($windowEnd + 5000)) + $rows[1..($rows.Count - 1)]
        New-BaselineFixture -ResourceRows $rows -PoolRows $goodPool -Dir (Join-Path $tmp 'order-outside')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'order-outside') -StartMs $windowStart -EndMs $windowEnd
    }
    New-Item -ItemType Directory -Path (Join-Path $tmp 'before') | Out-Null
    $beforeRows = @(Get-GoodResourceRows $base)
    $beforeRows = @(Edit-BaselineRowsField -Rows @($beforeRows[0]) -Field 'timestampMs' -Value ($windowStart - 1)) + $beforeRows[1..($beforeRows.Count - 1)]
    New-BaselineFixture -ResourceRows $beforeRows -PoolRows @(Get-GoodPoolRows $base (-3000) 60000) -Dir (Join-Path $tmp 'before')
    $before = $null
    try { $before = Assert-BaselineResources -RunDir (Join-Path $tmp 'before') -StartMs $windowStart -EndMs $windowEnd } catch { }
    Assert-True 'pre-window resource and pool samples are sliced, not corruption' (
        $null -ne $before -and $before.resourceSampleCount -eq 59 -and
        $before.resourceFirstTimestampMs -eq ($base + 2000) -and $before.poolFirstTimestampMs -eq $windowStart)
    New-Item -ItemType Directory -Path (Join-Path $tmp 'after') | Out-Null
    $afterRows = @($goodResources[0..($goodResources.Count - 2)]) + @(Edit-BaselineRowsField -Rows @($goodResources[-1]) -Field 'timestampMs' -Value ($windowEnd + 1))
    New-BaselineFixture -ResourceRows $afterRows -PoolRows $goodPool -Dir (Join-Path $tmp 'after')
    $after = $null
    try { $after = Assert-BaselineResources -RunDir (Join-Path $tmp 'after') -StartMs $windowStart -EndMs $windowEnd } catch { }
    Assert-True 'post-window resource sample is sliced and drain still proven on windowed tail' (
        $null -ne $after -and $after.resourceSampleCount -eq 59 -and
        $after.resourceLastTimestampMs -eq ($base + 59000) -and $after.drained)
    Assert-Throws 'all samples outside the window abort' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'outside-all') | Out-Null
        New-BaselineFixture -ResourceRows @(Get-GoodResourceRows ($base - 120000)) -PoolRows $goodPool -Dir (Join-Path $tmp 'outside-all')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'outside-all') -StartMs $windowStart -EndMs $windowEnd
    }

    # Missing or non-numeric required numbers abort (missing data is never treated as zero).
    foreach ($field in $BaselineResourceFields) {
        Assert-Throws "resources missing field $field aborts" {
            New-Item -ItemType Directory -Path (Join-Path $tmp ('res-missing-' + $field)) | Out-Null
            $rows = @(Remove-BaselineRowsField -Rows @(Get-GoodResourceRows $base) -Field $field)
            New-BaselineFixture -ResourceRows $rows -PoolRows $goodPool -Dir (Join-Path $tmp ('res-missing-' + $field))
            Assert-BaselineResources -RunDir (Join-Path $tmp ('res-missing-' + $field)) -StartMs $windowStart -EndMs $windowEnd
        }
        Assert-Throws "resources non-numeric field $field aborts" {
            New-Item -ItemType Directory -Path (Join-Path $tmp ('res-string-' + $field)) | Out-Null
            $rows = @(Get-GoodResourceRows $base)
            $rows = $rows[0..2] + @(Edit-BaselineRowsField -Rows @($rows[3]) -Field $field -Value 'oops') + $rows[4..($rows.Count - 1)]
            New-BaselineFixture -ResourceRows $rows -PoolRows $goodPool -Dir (Join-Path $tmp ('res-string-' + $field))
            Assert-BaselineResources -RunDir (Join-Path $tmp ('res-string-' + $field)) -StartMs $windowStart -EndMs $windowEnd
        }
    }
    Assert-Throws 'resources boolean field aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'res-bool') | Out-Null
        $rows = @(Get-GoodResourceRows $base)
        $rows = $rows[0..2] + @(Edit-BaselineRowsField -Rows @($rows[3]) -Field 'backendCpuMs' -Value $true) + $rows[4..($rows.Count - 1)]
        New-BaselineFixture -ResourceRows $rows -PoolRows $goodPool -Dir (Join-Path $tmp 'res-bool')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'res-bool') -StartMs $windowStart -EndMs $windowEnd
    }

    # Drain rule: the last three consecutive samples must each read zero.
    Assert-Throws 'non-zero drain counters in the final samples abort' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'drain-bad') | Out-Null
        $rows = @(Get-GoodResourceRows $base)
        $rows = $rows[0..($rows.Count - 2)] + @(Edit-BaselineRowsField -Rows @($rows[-1]) -Field 'permits' -Value 1)
        New-BaselineFixture -ResourceRows $rows -PoolRows $goodPool -Dir (Join-Path $tmp 'drain-bad')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'drain-bad') -StartMs $windowStart -EndMs $windowEnd
    }
    New-Item -ItemType Directory -Path (Join-Path $tmp 'drain-mid') | Out-Null
    $midRows = @(Get-GoodResourceRows $base)
    $midRows = $midRows[0..19] + @(Edit-BaselineRowsField -Rows @($midRows[20]) -Field 'ready' -Value 5) + $midRows[21..($midRows.Count - 1)]
    New-BaselineFixture -ResourceRows $midRows -PoolRows $goodPool -Dir (Join-Path $tmp 'drain-mid')
    $midOk = $true
    try { $null = Assert-BaselineResources -RunDir (Join-Path $tmp 'drain-mid') -StartMs $windowStart -EndMs $windowEnd } catch { $midOk = $false }
    Assert-True 'non-zero drain in an older sample does not abort' $midOk
    Assert-Throws 'too few samples to prove three consecutive drains aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'few') | Out-Null
        $rows = @(
            (New-ResourceRow -Ts $windowStart -Cpu 1000)
            (New-ResourceRow -Ts ($windowStart + 1000) -Cpu 2000)
        )
        New-BaselineFixture -ResourceRows $rows -PoolRows @(New-PoolRow -Ts $windowStart) -Dir (Join-Path $tmp 'few')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'few') -StartMs $windowStart -EndMs ($windowStart + 1000)    }
    Assert-Throws 'duplicated final timestamps cannot prove consecutive drains' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'dup') | Out-Null
        $rows = @(Get-GoodResourceRows $base)
        $rows = $rows[0..($rows.Count - 2)] + @(Edit-BaselineRowsField -Rows @($rows[-1]) -Field 'timestampMs' -Value $rows[-2].timestampMs)
        New-BaselineFixture -ResourceRows $rows -PoolRows $goodPool -Dir (Join-Path $tmp 'dup')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'dup') -StartMs $windowStart -EndMs $windowEnd
    }

    # Pool configuration and retention rules.
    Assert-Throws 'pool max other than the B0 value 10 aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'poolmax') | Out-Null
        $pool = @(Edit-BaselineRowsField -Rows @(Get-GoodPoolRows $base) -Field 'max' -Value 30)
        New-BaselineFixture -ResourceRows $goodResources -PoolRows $pool -Dir (Join-Path $tmp 'poolmax')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'poolmax') -StartMs $windowStart -EndMs $windowEnd
    }
    Assert-Throws 'pool missing field max aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'poolnomax') | Out-Null
        $pool = @(Remove-BaselineRowsField -Rows @(Get-GoodPoolRows $base) -Field 'max')
        New-BaselineFixture -ResourceRows $goodResources -PoolRows $pool -Dir (Join-Path $tmp 'poolnomax')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'poolnomax') -StartMs $windowStart -EndMs $windowEnd
    }
    foreach ($badRetention in @('oops', -1, 0, 1.5)) {
        $badDir = 'ret-' + ([regex]::Replace([string]$badRetention, '[^A-Za-z0-9]', '_'))
        Assert-Throws "bad retentionDays value '$badRetention' aborts" {
            New-Item -ItemType Directory -Path (Join-Path $tmp $badDir) | Out-Null
            $pool = @(Edit-BaselineRowsField -Rows @(Get-GoodPoolRows $base) -Field 'retentionDays' -Value $badRetention)
            New-BaselineFixture -ResourceRows $goodResources -PoolRows $pool -Dir (Join-Path $tmp $badDir)
            Assert-BaselineResources -RunDir (Join-Path $tmp $badDir) -StartMs $windowStart -EndMs $windowEnd
        }
    }
    Assert-Throws 'missing retentionDays field aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'ret-missing') | Out-Null
        $pool = @(Remove-BaselineRowsField -Rows @(Get-GoodPoolRows $base) -Field 'retentionDays')
        New-BaselineFixture -ResourceRows $goodResources -PoolRows $pool -Dir (Join-Path $tmp 'ret-missing')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'ret-missing') -StartMs $windowStart -EndMs $windowEnd
    }
    Assert-Throws 'retentionDays changing across the run aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'ret-change') | Out-Null
        $pool = @(Get-GoodPoolRows $base)
        $pool = $pool[0..4] + @(Edit-BaselineRowsField -Rows @($pool[5]) -Field 'retentionDays' -Value 5) + $pool[6..($pool.Count - 1)]
        New-BaselineFixture -ResourceRows $goodResources -PoolRows $pool -Dir (Join-Path $tmp 'ret-change')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'ret-change') -StartMs $windowStart -EndMs $windowEnd
    }
    New-Item -ItemType Directory -Path (Join-Path $tmp 'ret-tight') | Out-Null
    $tightPool = @(Edit-BaselineRowsField -Rows @(Get-GoodPoolRows $base) -Field 'retentionDays' -Value 1)
    New-BaselineFixture -ResourceRows $goodResources -PoolRows $tightPool -Dir (Join-Path $tmp 'ret-tight')
    $tight = Assert-BaselineResources -RunDir (Join-Path $tmp 'ret-tight') -StartMs $windowStart -EndMs $windowEnd
    Assert-True 'one-day retention over a short window covers the run' ($tight.retentionDays -eq 1 -and $tight.retentionCoversRun)

    # A retention shorter than the run window must be reported, not silently accepted.
    New-Item -ItemType Directory -Path (Join-Path $tmp 'ret-long') | Out-Null
    $longEnd = 86401000
    $longResources = @(Get-GoodResourceRows 0 5000 $longEnd 5000)
    $longPool = @(Edit-BaselineRowsField -Rows @(Get-GoodPoolRows 0 0 $longEnd 5000) -Field 'retentionDays' -Value 1)
    New-BaselineFixture -ResourceRows $longResources -PoolRows $longPool -Dir (Join-Path $tmp 'ret-long')
    $long = Assert-BaselineResources -RunDir (Join-Path $tmp 'ret-long') -StartMs 0 -EndMs $longEnd
    Assert-True 'long window reports retention that cannot cover the run' ($long.retentionDays -eq 1 -and -not $long.retentionCoversRun)

    # Pool numeric integrity and negative aggregates.
    Assert-Throws 'pool missing numeric field aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'poolmissing') | Out-Null
        $pool = @(Remove-BaselineRowsField -Rows @(Get-GoodPoolRows $base) -Field 'pending')
        New-BaselineFixture -ResourceRows $goodResources -PoolRows $pool -Dir (Join-Path $tmp 'poolmissing')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'poolmissing') -StartMs $windowStart -EndMs $windowEnd
    }
    Assert-Throws 'negative planner calls abort' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'poolneg') | Out-Null
        $pool = @(Get-GoodPoolRows $base)
        $pool = $pool[0..1] + @(Edit-BaselineRowsField -Rows @($pool[2]) -Field 'plannerCalls' -Value -1) + $pool[3..($pool.Count - 1)]
        New-BaselineFixture -ResourceRows $goodResources -PoolRows $pool -Dir (Join-Path $tmp 'poolneg')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'poolneg') -StartMs $windowStart -EndMs $windowEnd
    }

    # Cumulative snapshot regression: repeated and rising counters are valid and the
    # summary reports the last snapshot; a decreasing counter voids the run.
    New-Item -ItemType Directory -Path (Join-Path $tmp 'pool-flat') | Out-Null
    $flatPool = @()
    for ($offset = 0; $offset -le 60000; $offset += 1000) { $flatPool += (New-PoolRow -Ts ($base + $offset)) }
    New-BaselineFixture -ResourceRows $goodResources -PoolRows $flatPool -Dir (Join-Path $tmp 'pool-flat')
    $flat = Assert-BaselineResources -RunDir (Join-Path $tmp 'pool-flat') -StartMs $windowStart -EndMs $windowEnd
    Assert-True 'repeated cumulative counters pass and report the last snapshot, not their sum' (
        $flat.plannerCalls -eq 1 -and $flat.decisionCalls -eq 1 -and $flat.finalCalls -eq 1 -and
        $flat.plannerNanos -eq 1000000L -and $flat.decisionNanos -eq 2000000L -and $flat.finalNanos -eq 3000000L)
    Assert-Throws 'decreasing cumulative plannerCalls aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'pool-dec-calls') | Out-Null
        $pool = @(Get-GoodPoolRows $base)
        $pool = $pool[0..40] + @(Edit-BaselineRowsField -Rows @($pool[41]) -Field 'plannerCalls' -Value 3) + $pool[42..($pool.Count - 1)]
        New-BaselineFixture -ResourceRows $goodResources -PoolRows $pool -Dir (Join-Path $tmp 'pool-dec-calls')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'pool-dec-calls') -StartMs $windowStart -EndMs $windowEnd
    }
    Assert-Throws 'decreasing cumulative finalNanos aborts' {
        New-Item -ItemType Directory -Path (Join-Path $tmp 'pool-dec-nanos') | Out-Null
        $pool = @(Get-GoodPoolRows $base)
        $pool = $pool[0..40] + @(Edit-BaselineRowsField -Rows @($pool[41]) -Field 'finalNanos' -Value 3) + $pool[42..($pool.Count - 1)]
        New-BaselineFixture -ResourceRows $goodResources -PoolRows $pool -Dir (Join-Path $tmp 'pool-dec-nanos')
        Assert-BaselineResources -RunDir (Join-Path $tmp 'pool-dec-nanos') -StartMs $windowStart -EndMs $windowEnd
    }

    # Dictionary-shaped rows take the same validation path.
    $dictRejected = $false
    try { $null = Get-BaselineNumericField -Row @{ timestampMs = 1 } -Field 'backendCpuMs' -Label 'dict row' } catch { $dictRejected = $true }
    Assert-True 'dictionary row without the field aborts' $dictRejected
    Assert-True 'dictionary numeric field is returned' ((Get-BaselineNumericField -Row @{ permits = 2 } -Field 'permits' -Label 'dict row') -eq 2)
} finally {
    Remove-Item -LiteralPath $tmp -Recurse -Force -ErrorAction SilentlyContinue
}

foreach ($failure in $failures) { Write-Output ('FAIL ' + $failure) }
Write-Output ('BP-05 baseline resource checks passed: ' + $pass + ', failed: ' + $failures.Count)
if ($failures.Count -gt 0) { throw 'Baseline resource checks failed.' }
