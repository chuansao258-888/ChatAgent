# BP-06 / AC-06 offline v4 baseline publication validator. Dot-source this file; it never writes or publishes.

$BaselineTopLevelFields = @(
    'schemaVersion', 'batchId', 'runId', 'repetition', 'purpose', 'sourceSha', 'jarSha256',
    'users', 'seconds', 'cleanupVerified', 'exitCode', 'evidenceValid', 'performancePassed',
    'windowTps', 'submitted', 'successful', 'config'
)
$BaselineConfigFields = @(
    'agentConcurrency', 'agentPrefetch', 'hikariMaximumPoolSize', 'outboxPollIntervalMs',
    'outboxBatchSize', 'mockTtftMs', 'mockStreamTotalMs', 'entryEnabled', 'agentRunEnabled'
)
$BaselineB0Config = [ordered]@{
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

function Get-BaselineJsonProperty {
    param(
        [Parameter(Mandatory = $true)] $Value,
        [Parameter(Mandatory = $true)][string]$Name
    )
    foreach ($property in @($Value.PSObject.Properties)) {
        if ($property.Name -eq $Name) { return $property.Value }
    }
    return $null
}

function Test-BaselineJsonObject {
    param([Parameter(Mandatory = $true)] $Value)
    return ($Value -isnot [System.Array]) -and (@(Get-Member -InputObject $Value -MemberType CodeProperty).Count -eq 0)
}

function Assert-BaselineExactKeySet {
    param(
        [Parameter(Mandatory = $true)] $Value,
        [Parameter(Mandatory = $true)][string[]]$Expected,
        [Parameter(Mandatory = $true)][string]$Label
    )
    $actual = @(Get-Member -InputObject $Value -MemberType NoteProperty | ForEach-Object { $_.Name })
    $missing = @(Compare-Object -ReferenceObject ([string[]] $Expected) -DifferenceObject ([string[]] $actual) |
        Where-Object { $_.SideIndicator -eq '<=' } | ForEach-Object { $_.InputObject })
    $extra = @(Compare-Object -ReferenceObject ([string[]] $Expected) -DifferenceObject ([string[]] $actual) |
        Where-Object { $_.SideIndicator -eq '=>' } | ForEach-Object { $_.InputObject })
    if ($missing.Count -gt 0) {
        throw "Baseline publication rejected [SHAPE_MISSING]: $Label is missing $($missing -join ', ')."
    }
    if ($extra.Count -gt 0) {
        throw "Baseline publication rejected [SHAPE_UNEXPECTED]: $Label carries undeclared member(s) $($extra -join ', ')."
    }
}

function Assert-BaselineIntegerProperty {
    param(
        [Parameter(Mandatory = $true)][string]$Name,
        $Value,
        [int]$Minimum,
        [int]$Maximum
    )
    if ($null -eq $Value) { throw "Baseline publication rejected [FIELD_NULL]: $Name must not be null." }
    if (-not ($Value -is [int] -or $Value -is [long] -or $Value -is [double] -or $Value -is [decimal])) {
        throw "Baseline publication rejected [FIELD_NOT_INTEGER]: $Name must be an integral number."
    }
    $asDouble = [double] $Value
    if ([double]::IsNaN($asDouble) -or [double]::IsInfinity($asDouble) -or $asDouble -ne [math]::Floor($asDouble)) {
        throw "Baseline publication rejected [FIELD_NOT_INTEGRAL]: $Name must be an integral number."
    }
    if ($asDouble -lt $Minimum -or $asDouble -gt $Maximum) {
        throw "Baseline publication rejected [FIELD_RANGE]: $Name must be between $Minimum and $Maximum."
    }
    return [long] $asDouble
}

function Assert-BaselineNumberProperty {
    param(
        [Parameter(Mandatory = $true)][string]$Name,
        $Value,
        [switch]$NonNegative
    )
    if ($null -eq $Value) { throw "Baseline publication rejected [FIELD_NULL]: $Name must not be null." }
    if (-not ($Value -is [int] -or $Value -is [long] -or $Value -is [double] -or $Value -is [decimal])) {
        throw "Baseline publication rejected [FIELD_NOT_NUMBER]: $Name must be numeric."
    }
    $asDouble = [double] $Value
    if ([double]::IsNaN($asDouble) -or [double]::IsInfinity($asDouble)) {
        throw "Baseline publication rejected [FIELD_NOT_FINITE]: $Name must be finite."
    }
    if ($NonNegative -and $asDouble -lt 0) {
        throw "Baseline publication rejected [FIELD_NEGATIVE]: $Name must not be negative."
    }
    return $asDouble
}

function Assert-BaselineBooleanProperty {
    param(
        [Parameter(Mandatory = $true)][string]$Name,
        $Value
    )
    if ($null -eq $Value) { throw "Baseline publication rejected [FIELD_NULL]: $Name must not be null." }
    if ($Value -isnot [bool]) { throw "Baseline publication rejected [FIELD_NOT_BOOLEAN]: $Name must be a JSON boolean." }
    return $Value
}

function Assert-BaselineIdentifier {
    param(
        [Parameter(Mandatory = $true)][string]$Name,
        $Value
    )
    if ($null -eq $Value) { throw "Baseline publication rejected [FIELD_NULL]: $Name must not be null." }
    if ($Value -isnot [string] -or $Value -cnotmatch '^[a-z0-9][a-z0-9-]{7,127}$') {
        throw "Baseline publication rejected [FIELD_FORMAT]: $Name must be 8-128 lowercase alphanumeric or hyphen characters."
    }
    return $Value
}

function Assert-BaselineHexDigest {
    param(
        [Parameter(Mandatory = $true)][string]$Name,
        $Value,
        [Parameter(Mandatory = $true)][int[]]$Lengths
    )
    if ($null -eq $Value) { throw "Baseline publication rejected [FIELD_NULL]: $Name must not be null." }
    $ok = ($Value -is [string])
    if ($ok) {
        $matched = $false
        foreach ($length in $Lengths) {
            if ($Value -cmatch ('^[0-9a-f]{' + $length + '}$')) { $matched = $true }
        }
        $ok = $matched
    }
    if (-not $ok) {
        throw "Baseline publication rejected [FIELD_FORMAT]: $Name must be a lowercase hex digest of length $($Lengths -join ' or ')."
    }
    return $Value
}

function Read-BaselineAttemptJson {
    param([Parameter(Mandatory = $true)][string]$Directory)
    if (-not (Test-Path -LiteralPath $Directory -PathType Container)) {
        throw "Baseline publication rejected [DIRECTORY_MISSING]: '$Directory' is not an existing directory."
    }
    $baselinePath = Join-Path $Directory 'baseline.json'
    if (-not (Test-Path -LiteralPath $baselinePath -PathType Leaf)) {
        throw "Baseline publication rejected [BASELINE_MISSING]: '$Directory' has no baseline.json file."
    }
    $raw = Get-Content -Raw -LiteralPath $baselinePath
    if ([string]::IsNullOrWhiteSpace($raw)) {
        throw "Baseline publication rejected [JSON_INVALID]: '$baselinePath' is empty."
    }
    try {
        $parsed = ConvertFrom-Json $raw
    } catch {
        throw "Baseline publication rejected [JSON_INVALID]: '$baselinePath' is not valid JSON ($($_.Exception.Message))."
    }
    if ($null -eq $parsed -or -not (Test-BaselineJsonObject $parsed)) {
        throw "Baseline publication rejected [SHAPE_TYPE]: '$baselinePath' must contain a single JSON object."
    }
    return $parsed
}

function Read-BaselineAttempt {
    param([Parameter(Mandatory = $true)][string]$Directory)
    $document = Read-BaselineAttemptJson $Directory
    $schemaVersion = Assert-BaselineIntegerProperty 'schemaVersion' (Get-BaselineJsonProperty $document 'schemaVersion') 0 9999
    if ($schemaVersion -ne 4) {
        throw 'Baseline publication rejected [SCHEMA_VERSION]: baseline.json schemaVersion must be exactly 4; legacy v3 artifacts cannot be published.'
    }
    Assert-BaselineExactKeySet $document $BaselineTopLevelFields "'$Directory' baseline.json"

    $batchId = Assert-BaselineIdentifier 'batchId' (Get-BaselineJsonProperty $document 'batchId')
    $runId = Assert-BaselineIdentifier 'runId' (Get-BaselineJsonProperty $document 'runId')
    $repetition = [int] (Assert-BaselineIntegerProperty 'repetition' (Get-BaselineJsonProperty $document 'repetition') 1 3)
    $purpose = Get-BaselineJsonProperty $document 'purpose'
    if ($null -eq $purpose) { throw 'Baseline publication rejected [FIELD_NULL]: purpose must not be null.' }
    if ($purpose -isnot [string] -or $purpose -cne 'Formal') {
        throw 'Baseline publication rejected [FIELD_PROTOCOL]: purpose must be exactly ''Formal''; preflight and calibration attempts cannot be published.'
    }
    $sourceSha = Assert-BaselineHexDigest 'sourceSha' (Get-BaselineJsonProperty $document 'sourceSha') @(40, 64)
    $jarSha256 = Assert-BaselineHexDigest 'jarSha256' (Get-BaselineJsonProperty $document 'jarSha256') @(64)

    $users = Assert-BaselineIntegerProperty 'users' (Get-BaselineJsonProperty $document 'users') 1 1000000
    if ($users -ne 20) { throw 'Baseline publication rejected [FIELD_PROTOCOL]: users must be exactly 20 for the formal B0 baseline.' }
    $seconds = Assert-BaselineIntegerProperty 'seconds' (Get-BaselineJsonProperty $document 'seconds') 1 86400
    if ($seconds -ne 300) { throw 'Baseline publication rejected [FIELD_PROTOCOL]: seconds must be exactly 300 for the formal B0 baseline.' }

    $cleanupVerified = Assert-BaselineBooleanProperty 'cleanupVerified' (Get-BaselineJsonProperty $document 'cleanupVerified')
    if (-not $cleanupVerified) { throw 'Baseline publication rejected [CLEANUP_UNVERIFIED]: cleanupVerified must be true for every publishable attempt.' }
    $exitCode = Assert-BaselineIntegerProperty 'exitCode' (Get-BaselineJsonProperty $document 'exitCode') 0 2147483647
    if ($exitCode -ne 0) { throw 'Baseline publication rejected [FIELD_PROTOCOL]: exitCode must be 0 for a publishable attempt.' }
    $evidenceValid = Assert-BaselineBooleanProperty 'evidenceValid' (Get-BaselineJsonProperty $document 'evidenceValid')
    if (-not $evidenceValid) { throw 'Baseline publication rejected [EVIDENCE_INVALID]: evidenceValid must be true for every publishable attempt.' }
    $performancePassed = Assert-BaselineBooleanProperty 'performancePassed' (Get-BaselineJsonProperty $document 'performancePassed')

    $windowTps = Assert-BaselineNumberProperty 'windowTps' (Get-BaselineJsonProperty $document 'windowTps') -NonNegative
    $submitted = Assert-BaselineIntegerProperty 'submitted' (Get-BaselineJsonProperty $document 'submitted') 0 ([int]::MaxValue)
    $successful = Assert-BaselineIntegerProperty 'successful' (Get-BaselineJsonProperty $document 'successful') 0 ([int]::MaxValue)
    if ($submitted -le 0) { throw "Baseline publication rejected [RECONCILE_ZERO_SUBMITTED]: runId '$runId' submitted nothing and cannot form a formal baseline." }
    if ($successful -gt $submitted) { throw "Baseline publication rejected [RECONCILE_OVERFLOW]: runId '$runId' reports more successful turns than submitted." }

    $config = Get-BaselineJsonProperty $document 'config'
    if ($null -eq $config) { throw "Baseline publication rejected [FIELD_NULL]: '$Directory' baseline.json has no config object." }
    if (-not (Test-BaselineJsonObject $config)) { throw "Baseline publication rejected [SHAPE_TYPE]: '$Directory' baseline.json config must be a JSON object." }
    Assert-BaselineExactKeySet $config $BaselineConfigFields "'$Directory' baseline.json config"
    foreach ($field in $BaselineConfigFields) {
        $value = Get-BaselineJsonProperty $config $field
        if ($field -in @('entryEnabled', 'agentRunEnabled')) {
            Assert-BaselineBooleanProperty "config.$field" $value | Out-Null
            if ($value) {
                throw "Baseline publication rejected [FIELD_PROTOCOL]: config.$field must be false for the formal limiter-free B0 baseline."
            }
        } else {
            Assert-BaselineIntegerProperty "config.$field" $value 1 1000000 | Out-Null
            if ([double] $value -ne [double] $BaselineB0Config[$field]) {
                throw "Baseline publication rejected [FIELD_PROTOCOL]: config.$field must be $($BaselineB0Config[$field]) for the fixed B0 protocol."
            }
        }
    }

    return [pscustomobject]@{
        Directory = (Resolve-Path -LiteralPath $Directory).Path
        batchId = $batchId
        runId = $runId
        repetition = $repetition
        sourceSha = $sourceSha
        jarSha256 = $jarSha256
        performancePassed = $performancePassed
        windowTps = $windowTps
        submitted = $submitted
        successful = $successful
    }
}

function Assert-BaselinePublication {
    <#
    .SYNOPSIS
        Validates exactly three formal v4 baseline attempt directories (BP-06) and returns median/min/max throughput.
    .DESCRIPTION
        Read-only validator. It rejects any batch that is not three distinct, evidence-valid, limiter-free B0
        attempts produced by the same clean build, and never publishes, writes, or mutates artifacts.
    #>
    param(
        [Parameter(Mandatory = $true)][AllowEmptyCollection()][string[]]$Directories
    )
    $ErrorActionPreference = 'Stop'

    $attemptDirectories = @($Directories)
    if ($attemptDirectories.Count -ne 3) {
        throw "Baseline publication rejected [DIRECTORY_COUNT]: exactly three attempt directories are required but $($attemptDirectories.Count) were provided."
    }
    foreach ($directory in $attemptDirectories) {
        if ([string]::IsNullOrWhiteSpace($directory)) {
            throw 'Baseline publication rejected [DIRECTORY_EMPTY]: every attempt directory path must be a non-blank string.'
        }
    }
    $resolvedInputs = @()
    foreach ($directory in $attemptDirectories) {
        if (-not (Test-Path -LiteralPath $directory)) {
            throw "Baseline publication rejected [DIRECTORY_MISSING]: '$directory' does not exist."
        }
        $resolvedInputs += (Resolve-Path -LiteralPath $directory).Path
    }
    if ((@($resolvedInputs | Sort-Object -Unique)).Count -ne 3) {
        throw 'Baseline publication rejected [DIRECTORY_DUPLICATE]: the three attempt directories must be distinct paths.'
    }

    $attempts = @()
    for ($position = 0; $position -lt 3; $position++) {
        $attempts += Read-BaselineAttempt -Directory $resolvedInputs[$position]
    }
    $attempts = @($attempts | Sort-Object repetition)

    $batchIds = @($attempts | ForEach-Object { $_.batchId } | Sort-Object -Unique)
    if ($batchIds.Count -ne 1) {
        throw "Baseline publication rejected [BATCH_MISMATCH]: attempts span multiple batchIds ($($batchIds -join ', '))."
    }
    $sourceShas = @($attempts | ForEach-Object { $_.sourceSha } | Sort-Object -Unique)
    if ($sourceShas.Count -ne 1) {
        throw "Baseline publication rejected [CLEAN_BUILD_SOURCE]: attempts were built from different source SHAs ($($sourceShas -join ', '))."
    }
    $jarSha256s = @($attempts | ForEach-Object { $_.jarSha256 } | Sort-Object -Unique)
    if ($jarSha256s.Count -ne 1) {
        throw "Baseline publication rejected [CLEAN_BUILD_JAR]: attempts were run against different jar SHA-256 values ($($jarSha256s -join ', '))."
    }
    $runIds = @($attempts | ForEach-Object { $_.runId })
    if ((@($runIds | Sort-Object -Unique)).Count -ne 3) {
        throw 'Baseline publication rejected [RUN_ID_DUPLICATE]: each attempt must carry a unique runId.'
    }
    $repetitions = @($attempts | ForEach-Object { $_.repetition })
    if (($repetitions -join ',') -ne '1,2,3') {
        throw "Baseline publication rejected [REPETITION_SEQUENCE]: repetitions must cover 1, 2 and 3 exactly once (found $($repetitions -join ', '))."
    }

    $throughput = @($attempts | ForEach-Object { $_.windowTps })
    $sorted = @($throughput | Sort-Object)
    $median = [double] [math]::Round($sorted[1], 6)
    $minimum = [double] [math]::Round($sorted[0], 6)
    $maximum = [double] [math]::Round($sorted[2], 6)
    $allPerformancePassed = (@($attempts | Where-Object { -not $_.performancePassed }).Count -eq 0)

    return [pscustomobject]@{
        schemaVersion = 4
        batchId = $batchIds[0]
        sourceSha = $sourceShas[0]
        jarSha256 = $jarSha256s[0]
        allPerformancePassed = $allPerformancePassed
        attempts = $attempts
        median = $median
        min = $minimum
        max = $maximum
    }
}
