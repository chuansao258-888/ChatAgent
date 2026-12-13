# BP-06 / AC-06 offline contract for Assert-BaselinePublication. Synthetic temp fixtures only; no services, network, or real artifacts.

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'baseline-publication.ps1')

$workspace = Join-Path $env:TEMP ('chatagent-baseline-publication-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $workspace -Force | Out-Null

$DefaultSourceSha = 'a' * 64
$DefaultJarSha = '0123456789abcdef' * 4

function New-BaselineDir {
    param(
        [int]$Repetition = 1,
        [string]$RunId,
        [string]$BatchId = 'bp06-batch-0001',
        [string]$SourceSha = $DefaultSourceSha,
        [string]$JarSha256 = $DefaultJarSha,
        [string]$Purpose = 'Formal',
        [bool]$CleanupVerified = $true,
        [int]$ExitCode = 0,
        [bool]$EvidenceValid = $true,
        [bool]$PerformancePassed = $true,
        [double]$WindowTps = 1.0,
        [int]$Submitted = 100,
        [int]$Successful = 100,
        [int]$Users = 20,
        [int]$Seconds = 300,
        [int]$SchemaVersion = 4,
        [string[]]$Omit = @(),
        [scriptblock]$Mutate = $null,
        [string]$Raw = $null,
        [string]$ExtraTop = $null,
        [string]$ExtraConfig = $null,
        [string]$Name = $null
    )
    if (-not $RunId) { $RunId = "bp06-run-r$Repetition-0001" }
    if (-not $Name) { $Name = "attempt-$Repetition" }
    $dir = Join-Path $workspace $Name
    New-Item -ItemType Directory -Path $dir -Force | Out-Null
    $path = Join-Path $dir 'baseline.json'
    if ($PSBoundParameters.ContainsKey('Raw')) {
        [System.IO.File]::WriteAllText($path, $Raw)
        return $dir
    }
    $doc = [ordered]@{
        schemaVersion = $SchemaVersion
        batchId = $BatchId
        runId = $RunId
        repetition = $Repetition
        purpose = $Purpose
        sourceSha = $SourceSha
        jarSha256 = $JarSha256
        users = $Users
        seconds = $Seconds
        cleanupVerified = $CleanupVerified
        exitCode = $ExitCode
        evidenceValid = $EvidenceValid
        performancePassed = $PerformancePassed
        windowTps = $WindowTps
        submitted = $Submitted
        successful = $Successful
        config = [ordered]@{
            agentConcurrency = 5
            agentPrefetch = 5
            hikariMaximumPoolSize = 10
            outboxPollIntervalMs = 500
            outboxBatchSize = 10
            mockTtftMs = 100
            mockStreamTotalMs = 200
            entryEnabled = $false
            agentRunEnabled = $false
        }
    }
    foreach ($field in $Omit) { $doc.Remove($field) }
    $json = $doc | ConvertTo-Json -Depth 6
    $obj = ConvertFrom-Json $json
    if ($Mutate) { & $Mutate $obj }
    $json = $obj | ConvertTo-Json -Depth 6
    if ($ExtraTop) {
        $json = $json.Substring(0, $json.LastIndexOf('}')) + ',' + $ExtraTop.TrimStart(',') + "`n}"
    }
    if ($ExtraConfig) {
        $json = $json -replace '("agentRunEnabled"\s*:\s*(?:true|false))', ('${1},' + $ExtraConfig.TrimStart(','))
    }
    [System.IO.File]::WriteAllText($path, $json)
    return $dir
}

function New-ValidDirs {
    param([double[]]$Tps = @(1.0, 1.0, 1.0))
    $dirs = @()
    for ($r = 1; $r -le 3; $r++) {
        $dirs += New-BaselineDir -Repetition $r -WindowTps $Tps[$r - 1] -Name ("valid-" + [guid]::NewGuid().ToString('N').Substring(0, 8) + "-r$r")
    }
    return , $dirs
}

function Get-WorkspaceSignature([string]$Root) {
    @(Get-ChildItem -LiteralPath $Root -Recurse -Force -File |
        ForEach-Object { "$($_.FullName.Substring($Root.Length))|$($_.Length)|$((Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash)" } |
        Sort-Object) -join "`n"
}

function Assert-BaselineRejection {
    param([string]$Name, [string[]]$Reason, [string[]]$Directories)
    $detected = $false
    $detail = ''
    try {
        Assert-BaselinePublication -Directories $Directories | Out-Null
    } catch {
        $detected = $true
        $detail = $_.Exception.Message
    }
    if (-not $detected) { throw "Baseline publication case '$Name' was accepted; expected rejection [$($Reason -join ' or ')]." }
    $matched = $false
    foreach ($candidate in $Reason) {
        if ($detail.StartsWith("Baseline publication rejected [$candidate]", [System.StringComparison]::Ordinal)) { $matched = $true }
    }
    if (-not $matched) {
        throw "Baseline publication case '$Name' failed for the wrong reason. Expected [$($Reason -join ' or ')], got: $detail"
    }
}

try {
    # Positive: three valid formal attempts yield median/min/max without touching artifacts.
    $validDirs = New-ValidDirs -Tps @(0.8, 1.2, 1.0)
    $signatureBefore = Get-WorkspaceSignature $workspace
    $verdict = Assert-BaselinePublication -Directories $validDirs
    if ($verdict.median -ne 1.0 -or $verdict.min -ne 0.8 -or $verdict.max -ne 1.2) {
        throw "Baseline publication aggregated wrong statistics: median=$($verdict.median) min=$($verdict.min) max=$($verdict.max)."
    }
    if ($verdict.batchId -ne 'bp06-batch-0001' -or -not $verdict.allPerformancePassed) {
        throw 'Baseline publication summary does not carry the verified batch identity.'
    }
    $ordered = @($verdict.attempts | ForEach-Object { $_.repetition })
    if (($ordered -join ',') -ne '1,2,3') { throw 'Baseline publication attempts are not ordered by repetition.' }
    if ((Get-WorkspaceSignature $workspace) -ne $signatureBefore) {
        throw 'Assert-BaselinePublication mutated the temp workspace.'
    }

    $validatorSource = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot 'baseline-publication.ps1')
    if ($validatorSource -match '(?i)\b(Set-Content|Add-Content|Out-File|New-Item|Remove-Item|Move-Item|Copy-Item|Invoke-WebRequest|Invoke-Expression)\b') {
        throw 'The BP-06 validator must stay read-only but contains a mutating or publishing command.'
    }

    # performancePassed=false keeps the batch publishable but blocks the compliance claim.
    $degraded = New-ValidDirs
    $degradedPath = Join-Path $degraded[1] 'baseline.json'
    $degradedDoc = Get-Content -Raw -LiteralPath $degradedPath | ConvertFrom-Json
    $degradedDoc.performancePassed = $false
    $degradedDoc | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $degradedPath -Encoding UTF8
    $degradedVerdict = Assert-BaselinePublication -Directories $degraded
    if ($degradedVerdict.allPerformancePassed) { throw 'Baseline publication claimed performance compliance with a failed attempt.' }

    # Aggregation must not depend on the order the attempt directories are supplied.
    $again = Assert-BaselinePublication -Directories @($validDirs[2], $validDirs[0], $validDirs[1])
    if ($again.median -ne 1.0 -or $again.min -ne 0.8 -or $again.max -ne 1.2) {
        throw 'Baseline publication statistics changed with directory order.'
    }

    # Directory-surface negatives.
    Assert-BaselineRejection 'blank-dir-path' 'DIRECTORY_EMPTY' @('   ', $validDirs[1], $validDirs[2])
    Assert-BaselineRejection 'two-directories' 'DIRECTORY_COUNT' @($validDirs[0], $validDirs[1])
    Assert-BaselineRejection 'four-directories' 'DIRECTORY_COUNT' @($validDirs + $validDirs[0])
    Assert-BaselineRejection 'nonexistent' 'DIRECTORY_MISSING' @($validDirs[0], $validDirs[1], (Join-Path $workspace 'ghost-dir'))
    Assert-BaselineRejection 'duplicate-dir' 'DIRECTORY_DUPLICATE' @($validDirs[0], $validDirs[0], $validDirs[2])
    Assert-BaselineRejection 'file-as-dir' 'DIRECTORY_MISSING' @($validDirs[0], $validDirs[1], (Join-Path $validDirs[2] 'baseline.json'))
    $noJson = Join-Path $workspace 'empty-attempt'
    New-Item -ItemType Directory -Path $noJson -Force | Out-Null
    Assert-BaselineRejection 'missing-json' 'BASELINE_MISSING' @($validDirs[0], $validDirs[1], $noJson)
    Assert-BaselineRejection 'blank-json' 'JSON_INVALID' @($validDirs[0], $validDirs[1], (New-BaselineDir -Name 'blank-json' -Raw '   '))
    Assert-BaselineRejection 'broken-json' 'JSON_INVALID' @($validDirs[0], $validDirs[1], (New-BaselineDir -Name 'broken-json' -Raw '{"schemaVersion":4,,}'))
    Assert-BaselineRejection 'array-json' 'SHAPE_TYPE' @($validDirs[0], $validDirs[1], (New-BaselineDir -Name 'array-json' -Raw '[1,2,3]'))

    # Shape and version negatives.
    foreach ($badVersion in @(3, 5, 'four')) {
        $reason = if ($badVersion -is [string]) { 'FIELD_NOT_INTEGER' } else { 'SCHEMA_VERSION' }
        $dirs = New-ValidDirs
        $p = Join-Path $dirs[0] 'baseline.json'
        $d = Get-Content -Raw -LiteralPath $p | ConvertFrom-Json
        $d.schemaVersion = $badVersion
        $d | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $p -Encoding UTF8
        Assert-BaselineRejection "schema-$badVersion" $reason $dirs
    }
    Assert-BaselineRejection 'missing-key' 'SHAPE_MISSING' @($validDirs[0], $validDirs[1],
        (New-BaselineDir -Name 'missing-key' -Omit @('submitted')))
    Assert-BaselineRejection 'extra-top' 'SHAPE_UNEXPECTED' @($validDirs[0], $validDirs[1],
        (New-BaselineDir -Name 'extra-top' -ExtraTop '"note":"manual override"'))
    Assert-BaselineRejection 'null-key' 'FIELD_NULL' @($validDirs[0], $validDirs[1],
        (New-BaselineDir -Name 'null-key' -Mutate { param($o) $o.successful = $null }))

    # Field constraint negatives (each on attempt 3 of an otherwise valid batch).
    $fieldCases = @(
        @{ Name = 'batch-short'; Reason = 'FIELD_FORMAT'; Mutate = { param($o) $o.batchId = 'x1' } }
        @{ Name = 'run-space'; Reason = 'FIELD_FORMAT'; Mutate = { param($o) $o.runId = 'bp 06 run' } }
        @{ Name = 'source-upper'; Reason = 'FIELD_FORMAT'; Mutate = { param($o) $o.sourceSha = ('A' * 64) } }
        @{ Name = 'source-short'; Reason = 'FIELD_FORMAT'; Mutate = { param($o) $o.sourceSha = ('a' * 39) } }
        @{ Name = 'jar-sha1'; Reason = 'FIELD_FORMAT'; Mutate = { param($o) $o.jarSha256 = ('c' * 40) } }
        @{ Name = 'jar-upper'; Reason = 'FIELD_FORMAT'; Mutate = { param($o) $o.jarSha256 = ('0123456789ABCDEF' * 4) } }
        @{ Name = 'run-upper'; Reason = 'FIELD_FORMAT'; Mutate = { param($o) $o.runId = 'BP06-RUN-R3-0001' } }
        @{ Name = 'purpose-lower'; Reason = 'FIELD_PROTOCOL'; Mutate = { param($o) $o.purpose = 'formal' } }
        @{ Name = 'purpose-preflight'; Reason = 'FIELD_PROTOCOL'; Mutate = { param($o) $o.purpose = 'Preflight' } }
        @{ Name = 'repetition-zero'; Reason = 'FIELD_RANGE'; Mutate = { param($o) $o.repetition = 0 } }
        @{ Name = 'repetition-str'; Reason = 'FIELD_NOT_INTEGER'; Mutate = { param($o) $o.repetition = '3' } }
        @{ Name = 'cleanup-false'; Reason = 'CLEANUP_UNVERIFIED'; Mutate = { param($o) $o.cleanupVerified = $false } }
        @{ Name = 'cleanup-str'; Reason = 'FIELD_NOT_BOOLEAN'; Mutate = { param($o) $o.cleanupVerified = 'true' } }
        @{ Name = 'exit-one'; Reason = 'FIELD_PROTOCOL'; Mutate = { param($o) $o.exitCode = 1 } }
        @{ Name = 'evidence-false'; Reason = 'EVIDENCE_INVALID'; Mutate = { param($o) $o.evidenceValid = $false } }
        @{ Name = 'perf-str'; Reason = 'FIELD_NOT_BOOLEAN'; Mutate = { param($o) $o.performancePassed = 'yes' } }
        @{ Name = 'tps-negative'; Reason = 'FIELD_NEGATIVE'; Mutate = { param($o) $o.windowTps = -0.5 } }
        @{ Name = 'tps-str'; Reason = 'FIELD_NOT_NUMBER'; Mutate = { param($o) $o.windowTps = 'fast' } }
        @{ Name = 'submitted-zero'; Reason = 'RECONCILE_ZERO_SUBMITTED'; Mutate = { param($o) $o.submitted = 0; $o.successful = 0 } }
        @{ Name = 'successful-over'; Reason = 'RECONCILE_OVERFLOW'; Mutate = { param($o) $o.successful = 101 } }
        @{ Name = 'successful-str'; Reason = 'FIELD_NOT_INTEGER'; Mutate = { param($o) $o.successful = 'many' } }
        @{ Name = 'submitted-float'; Reason = 'FIELD_NOT_INTEGRAL'; Mutate = { param($o) $o.submitted = 100.5 } }
        @{ Name = 'users-21'; Reason = 'FIELD_PROTOCOL'; Mutate = { param($o) $o.users = 21 } }
        @{ Name = 'seconds-299'; Reason = 'FIELD_PROTOCOL'; Mutate = { param($o) $o.seconds = 299 } }
        @{ Name = 'config-null'; Reason = 'FIELD_NULL'; Mutate = { param($o) $o.config = $null } }
        @{ Name = 'config-prefetch'; Reason = 'FIELD_PROTOCOL'; Mutate = { param($o) $o.config.agentPrefetch = 4 } }
        @{ Name = 'config-poll-float'; Reason = 'FIELD_NOT_INTEGRAL'; Mutate = { param($o) $o.config.outboxPollIntervalMs = 500.5 } }
        @{ Name = 'config-entry-on'; Reason = 'FIELD_PROTOCOL'; Mutate = { param($o) $o.config.entryEnabled = $true } }
        @{ Name = 'config-agent-on'; Reason = 'FIELD_PROTOCOL'; Mutate = { param($o) $o.config.agentRunEnabled = $true } }
    )
    foreach ($case in $fieldCases) {
        $dirs = New-ValidDirs
        $p = Join-Path $dirs[2] 'baseline.json'
        $d = Get-Content -Raw -LiteralPath $p | ConvertFrom-Json
        & $case.Mutate $d
        $d | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $p -Encoding UTF8
        Assert-BaselineRejection $case.Name $case.Reason $dirs
    }
    Assert-BaselineRejection 'config-extra' 'SHAPE_UNEXPECTED' @($validDirs[0], $validDirs[1],
        (New-BaselineDir -Name 'config-extra' -ExtraConfig '"rerankCandidates":12'))
    $finSrcJson = Get-Content -Raw -LiteralPath (Join-Path (New-BaselineDir -Name 'fin-src' -Repetition 3) 'baseline.json')
    $infJson = $finSrcJson -replace '"windowTps"\s*:\s*1(\.0+)?', '"windowTps": 1e999'
    if ($infJson -eq $finSrcJson) { throw 'Fixture failed to inject a non-finite windowTps value.' }
    # An overflow throughput literal must never publish. Windows PowerShell 5.1 rejects it at JSON parse
    # time; PowerShell 7 parses it to Infinity and the validator rejects the value.
    Assert-BaselineRejection 'tps-infinite' @('FIELD_NOT_FINITE', 'JSON_INVALID') @($validDirs[0], $validDirs[1],
        (New-BaselineDir -Name 'tps-infinite' -Raw $infJson))
    $cfgSrcDir = New-BaselineDir -Name 'cfg-src' -Repetition 3
    $cfgRaw = (Get-Content -Raw -LiteralPath (Join-Path $cfgSrcDir 'baseline.json')) -replace '"agentPrefetch"\s*:\s*5,', ''
    Assert-BaselineRejection 'config-missing-field' 'SHAPE_MISSING' @($validDirs[0], $validDirs[1],
        (New-BaselineDir -Name 'config-missing-field' -Raw $cfgRaw))

    # Cross-attempt negatives.
    $dirs = New-ValidDirs
    $p = Join-Path $dirs[1] 'baseline.json'
    $d = Get-Content -Raw -LiteralPath $p | ConvertFrom-Json
    $d.batchId = 'bp06-batch-9999'
    $d | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $p -Encoding UTF8
    Assert-BaselineRejection 'batch-split' 'BATCH_MISMATCH' $dirs

    $dirs = New-ValidDirs
    $p = Join-Path $dirs[2] 'baseline.json'
    $d = Get-Content -Raw -LiteralPath $p | ConvertFrom-Json
    $d.sourceSha = ('f' * 64)
    $d | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $p -Encoding UTF8
    Assert-BaselineRejection 'source-drift' 'CLEAN_BUILD_SOURCE' $dirs

    $dirs = New-ValidDirs
    $p = Join-Path $dirs[2] 'baseline.json'
    $d = Get-Content -Raw -LiteralPath $p | ConvertFrom-Json
    $d.jarSha256 = ('e' * 64)
    $d | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $p -Encoding UTF8
    Assert-BaselineRejection 'jar-rebuild' 'CLEAN_BUILD_JAR' $dirs

    $dirs = New-ValidDirs
    $p = Join-Path $dirs[1] 'baseline.json'
    $d = Get-Content -Raw -LiteralPath $p | ConvertFrom-Json
    $doc2 = Get-Content -Raw -LiteralPath (Join-Path $dirs[2] 'baseline.json') | ConvertFrom-Json
    $d.runId = $doc2.runId
    $d | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $p -Encoding UTF8
    Assert-BaselineRejection 'run-duplicate' 'RUN_ID_DUPLICATE' $dirs

    $dirs = New-ValidDirs
    $p = Join-Path $dirs[2] 'baseline.json'
    $d = Get-Content -Raw -LiteralPath $p | ConvertFrom-Json
    $d.repetition = 2
    $d | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $p -Encoding UTF8
    Assert-BaselineRejection 'repetition-duplicate' 'REPETITION_SEQUENCE' $dirs

    # The fixed B0 protocol is a single per-attempt authority, so any cross-attempt config drift is
    # already rejected as FIELD_PROTOCOL before aggregation.
    $dirs = @()
    for ($r = 1; $r -le 3; $r++) {
        $dirs += New-BaselineDir -Repetition $r -Name ("drift-r$r") -Mutate $(if ($r -eq 3) { { param($o) $o.config.agentConcurrency = 6 } } else { $null })
    }
    Assert-BaselineRejection 'protocol-drift' 'FIELD_PROTOCOL' $dirs

    Write-Output 'BASELINE_PUBLICATION_PASS'
} finally {
    $resolved = [System.IO.Path]::GetFullPath($workspace)
    if (-not $resolved.StartsWith([System.IO.Path]::GetFullPath($env:TEMP) + [System.IO.Path]::DirectorySeparatorChar,
            [System.StringComparison]::OrdinalIgnoreCase)) {
        throw 'Refusing to clean a baseline-publication test path outside the OS temp directory.'
    }
    if (Test-Path -LiteralPath $resolved) { Remove-Item -LiteralPath $resolved -Recurse -Force }
}
