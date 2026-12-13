# BP-06 / AC-06 / BP-D12 independent v4 baseline publisher.
# Selects one completed formal campaign, re-verifies all five attempts and the three
# formal repetitions, then appends deterministic entries to both tracked indexes and
# writes BASELINE_V4.md. Every validation runs before the first file is written.

param(
    [Parameter(Mandatory = $true)][string]$CampaignPath,
    [string]$ArtifactRoot,
    [string]$ReportPath,
    [string]$IndexPath,
    [string]$RetentionIndexPath
)

$ErrorActionPreference = 'Stop'

# PowerShell 5.1 binds -File parameter defaults before $PSScriptRoot is available when a
# mandatory argument is supplied, so the path defaults are resolved here in the script body.
if ([string]::IsNullOrWhiteSpace($ArtifactRoot)) {
    $ArtifactRoot = Join-Path $PSScriptRoot '..\artifacts'
}
if ([string]::IsNullOrWhiteSpace($ReportPath)) {
    $ReportPath = Join-Path $PSScriptRoot '..\BASELINE_V4.md'
}
if ([string]::IsNullOrWhiteSpace($IndexPath)) {
    $IndexPath = Join-Path $PSScriptRoot '..\CAPACITY_RUN_INDEX.json'
}
if ([string]::IsNullOrWhiteSpace($RetentionIndexPath)) {
    $RetentionIndexPath = Join-Path $PSScriptRoot '..\ARTIFACT_RETENTION_INDEX.json'
}

# The v4 validator is deliberately read-only and is the sole owner of the three-formal
# publication verdict; this publisher only selects, cross-checks and records its result.
. (Join-Path $PSScriptRoot 'baseline-publication.ps1')

$Invariant = [System.Globalization.CultureInfo]::InvariantCulture
$WorkloadVersion = 'single-turn-closed-v4'

function New-CodeError {
    param([string]$Code, [string]$Message)
    return "[$Code] $Message"
}

# PowerShell 7 parses ISO date-like strings into DateTime by default, which would rewrite
# historical index values. Use -DateKind String where the host supports it so both hosts
# parse JSON strings identically.
$script:JsonDateKindSupported = $null
function ConvertFrom-JsonPreserveStrings {
    param([string]$Text)
    if ($null -eq $script:JsonDateKindSupported) {
        $command = Get-Command ConvertFrom-Json -ErrorAction SilentlyContinue
        $script:JsonDateKindSupported = ($null -ne $command -and $command.Parameters.ContainsKey('DateKind'))
    }
    if ($script:JsonDateKindSupported) {
        return ($Text | ConvertFrom-Json -DateKind String)
    }
    return ($Text | ConvertFrom-Json)
}

function Throw-Code {
    param([string]$Code, [string]$Message)
    throw (New-CodeError $Code $Message)
}

function Get-Prop {
    param($Value, [string]$Name)
    if ($null -eq $Value) { return $null }
    $property = $Value.PSObject.Properties[$Name]
    if ($null -eq $property) { return $null }
    return , $property.Value
}

function Get-NestedProp {
    param($Value, [string[]]$Path)
    $current = $Value
    foreach ($name in $Path) {
        $current = Get-Prop $current $name
        if ($null -eq $current) { return $null }
    }
    return , $current
}

function Assert-IntegerValue {
    param($Value, [string]$Label, [string]$Code)
    if ($null -eq $Value) { Throw-Code $Code "$Label must not be null." }
    $numeric = $Value -is [int] -or $Value -is [long] -or $Value -is [double] -or
        $Value -is [decimal] -or $Value -is [single] -or $Value -is [int16] -or
        $Value -is [byte] -or $Value -is [sbyte] -or $Value -is [uint16] -or
        $Value -is [uint32] -or $Value -is [uint64]
    if (-not $numeric) { Throw-Code $Code "$Label must be an integral number." }
    $asDouble = [double] $Value
    if ([double]::IsNaN($asDouble) -or [double]::IsInfinity($asDouble) -or
        $asDouble -ne [math]::Floor($asDouble)) {
        Throw-Code $Code "$Label must be an integral number."
    }
    return [long] $asDouble
}

function Assert-NumberValue {
    param($Value, [string]$Label, [string]$Code)
    if ($null -eq $Value) { Throw-Code $Code "$Label must not be null." }
    $numeric = $Value -is [int] -or $Value -is [long] -or $Value -is [double] -or
        $Value -is [decimal] -or $Value -is [single]
    if (-not $numeric) { Throw-Code $Code "$Label must be numeric." }
    $asDouble = [double] $Value
    if ([double]::IsNaN($asDouble) -or [double]::IsInfinity($asDouble)) {
        Throw-Code $Code "$Label must be finite."
    }
    return $asDouble
}

function Assert-BooleanValue {
    param($Value, [string]$Label, [string]$Code)
    if ($Value -isnot [bool]) { Throw-Code $Code "$Label must be a JSON boolean." }
    return $Value
}

function Assert-StringValue {
    param($Value, [string]$Label, [string]$Code)
    if ($Value -isnot [string] -or [string]::IsNullOrWhiteSpace($Value)) {
        Throw-Code $Code "$Label must be a non-empty string."
    }
    return $Value
}

function Assert-HexValue {
    param($Value, [string]$Label, [string]$Code, [int[]]$Lengths)
    if ($Value -isnot [string]) { Throw-Code $Code "$Label must be a lowercase hex digest." }
    foreach ($length in $Lengths) {
        if ($Value -cmatch ('^[0-9a-f]{' + $length + '}$')) { return $Value }
    }
    Throw-Code $Code "$Label must be a lowercase hex digest of length $($Lengths -join ' or ')."
}

function Read-JsonObjectFile {
    param([string]$Path, [string]$MissingCode, [string]$InvalidCode)
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        Throw-Code $MissingCode "'$Path' is missing."
    }
    $raw = [System.IO.File]::ReadAllText($Path)
    if ([string]::IsNullOrWhiteSpace($raw)) {
        Throw-Code $InvalidCode "'$Path' is empty."
    }
    try { $document = ConvertFrom-JsonPreserveStrings $raw } catch {
        Throw-Code $InvalidCode "'$Path' is not valid JSON."
    }
    if ($null -eq $document -or $document -is [System.Array] -or
        -not ($document -is [System.Management.Automation.PSCustomObject])) {
        Throw-Code $InvalidCode "'$Path' must contain a single JSON object."
    }
    return $document
}

function ConvertTo-CanonicalString {
    param([string]$Value)
    $builder = New-Object System.Text.StringBuilder
    [void]$builder.Append('"')
    foreach ($character in $Value.ToCharArray()) {
        if ($character -eq '"') { [void]$builder.Append('\"') }
        elseif ($character -eq '\') { [void]$builder.Append('\\') }
        elseif ($character -eq "`b") { [void]$builder.Append('\b') }
        elseif ($character -eq "`f") { [void]$builder.Append('\f') }
        elseif ($character -eq "`n") { [void]$builder.Append('\n') }
        elseif ($character -eq "`r") { [void]$builder.Append('\r') }
        elseif ($character -eq "`t") { [void]$builder.Append('\t') }
        else {
            $code = [int] $character
            if ($code -lt 32 -or $code -gt 126) {
                [void]$builder.Append('\u' + $code.ToString('x4', $Invariant))
            } else {
                [void]$builder.Append($character)
            }
        }
    }
    [void]$builder.Append('"')
    return $builder.ToString()
}

function ConvertTo-CanonicalNumber {
    param($Value)
    if ($Value -is [decimal]) {
        return ([decimal] $Value).ToString($Invariant)
    }
    if ($Value -is [double] -or $Value -is [single]) {
        $asDouble = [double] $Value
        if ([double]::IsNaN($asDouble) -or [double]::IsInfinity($asDouble)) {
            throw 'Canonical JSON cannot represent a non-finite number.'
        }
        if ($asDouble -eq [math]::Floor($asDouble) -and [math]::Abs($asDouble) -lt 9007199254740992.0) {
            return ([long] $asDouble).ToString($Invariant)
        }
        return $asDouble.ToString('R', $Invariant)
    }
    return ([long] $Value).ToString($Invariant)
}

function ConvertTo-CanonicalJson {
    param($Value)
    if ($null -eq $Value) { return 'null' }
    if ($Value -is [datetime]) {
        $iso = $Value.ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss.fffffff'Z'", $Invariant)
        return ConvertTo-CanonicalString $iso
    }
    if ($Value -is [bool]) {
        if ($Value) { return 'true' } else { return 'false' }
    }
    if ($Value -is [string] -or $Value -is [char]) {
        return ConvertTo-CanonicalString ([string] $Value)
    }
    $numeric = $Value -is [int] -or $Value -is [long] -or $Value -is [double] -or
        $Value -is [decimal] -or $Value -is [single] -or $Value -is [int16] -or
        $Value -is [byte] -or $Value -is [sbyte] -or $Value -is [uint16] -or
        $Value -is [uint32] -or $Value -is [uint64]
    if ($numeric) { return ConvertTo-CanonicalNumber $Value }
    if ($Value -is [System.Collections.IDictionary]) {
        [string[]] $keys = @($Value.Keys | ForEach-Object { [string] $_ })
        [Array]::Sort($keys, [System.StringComparer]::Ordinal)
        $parts = @()
        foreach ($key in $keys) {
            $parts += (ConvertTo-CanonicalString $key) + ':' + (ConvertTo-CanonicalJson $Value[$key])
        }
        return '{' + ($parts -join ',') + '}'
    }
    if ($Value -is [System.Management.Automation.PSCustomObject]) {
        [string[]] $names = @($Value.PSObject.Properties | ForEach-Object { $_.Name })
        [Array]::Sort($names, [System.StringComparer]::Ordinal)
        $parts = @()
        foreach ($name in $names) {
            $parts += (ConvertTo-CanonicalString $name) + ':' + (ConvertTo-CanonicalJson (Get-Prop $Value $name))
        }
        return '{' + ($parts -join ',') + '}'
    }
    if ($Value -is [System.Collections.IEnumerable]) {
        $parts = @()
        foreach ($item in $Value) { $parts += ConvertTo-CanonicalJson $item }
        return '[' + ($parts -join ',') + ']'
    }
    return ConvertTo-CanonicalString ([string] $Value)
}

function Get-CanonicalDocumentHash {
    param([string[]]$Paths = @(), $Fallback = $null)
    $stream = New-Object System.IO.MemoryStream
    try {
        if ($Paths.Count -gt 0) {
            $envelope = [ordered]@{}
            foreach ($path in $Paths) {
                $envelope[[System.IO.Path]::GetFileName($path)] =
                    Read-JsonObjectFile $path 'CAMPAIGN_ARTIFACT_MISSING' 'CAMPAIGN_ARTIFACT_JSON'
            }
            $text = ConvertTo-CanonicalJson $envelope
        } else {
            $text = ConvertTo-CanonicalJson $Fallback
        }
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($text)
        $stream.Write($bytes, 0, $bytes.Length)
        $sha = [System.Security.Cryptography.SHA256]::Create()
        try { $hash = $sha.ComputeHash($stream.ToArray()) } finally { $sha.Dispose() }
    } finally {
        $stream.Dispose()
    }
    return ([System.BitConverter]::ToString($hash) -replace '-', '').ToLowerInvariant()
}

function Get-AttemptDirectoryPath {
    param($Attempt, [string]$Root)
    $declared = Get-Prop $Attempt 'directory'
    if ($declared -is [string] -and -not [string]::IsNullOrWhiteSpace($declared) -and
        (Test-Path -LiteralPath $declared -PathType Container)) {
        return (Resolve-Path -LiteralPath $declared).Path
    }
    $runId = Get-Prop $Attempt 'runId'
    if ($runId -isnot [string] -or [string]::IsNullOrWhiteSpace($runId)) { return $null }
    $candidate = Join-Path $Root $runId
    if (Test-Path -LiteralPath $candidate -PathType Container) {
        return (Resolve-Path -LiteralPath $candidate).Path
    }
    return $null
}

function Get-IssueList {
    param($Value)
    $issues = @()
    if ($null -eq $Value) { return , $issues }
    foreach ($item in @($Value)) {
        if ($null -eq $item) { continue }
        $text = [string] $item
        if (-not [string]::IsNullOrWhiteSpace($text)) { $issues += $text }
    }
    return , $issues
}

function ConvertTo-StableIsoString {
    param($Value, [string]$Label)
    if ($Value -is [datetime]) {
        return $Value.ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss.fffffff'Z'", $Invariant)
    }
    if ($Value -is [string] -and -not [string]::IsNullOrWhiteSpace($Value)) { return $Value }
    Throw-Code 'CAMPAIGN_IDENTITY' "$Label must be a non-empty timestamp."
}

function Normalize-Attempt {
    param($Attempt, [int]$Index)
    if ($null -eq $Attempt -or $Attempt -is [System.Array] -or
        -not ($Attempt -is [System.Management.Automation.PSCustomObject])) {
        Throw-Code 'CAMPAIGN_ATTEMPTS' "attempt #$Index must be a JSON object."
    }
    $purpose = Assert-StringValue (Get-Prop $Attempt 'purpose') "attempt #$Index purpose" 'CAMPAIGN_ATTEMPTS'
    if ($purpose -cne 'Smoke' -and $purpose -cne 'Preflight' -and $purpose -cne 'Formal') {
        Throw-Code 'CAMPAIGN_ATTEMPTS' "attempt #$Index purpose '$purpose' is not Smoke, Preflight or Formal."
    }
    $runId = Assert-StringValue (Get-Prop $Attempt 'runId') "attempt #$Index runId" 'CAMPAIGN_ATTEMPTS'
    $issues = Get-IssueList (Get-Prop $Attempt 'invalidIssues')
    return [pscustomobject]@{
        Raw             = $Attempt
        Purpose         = $purpose
        Repetition      = [int] (Assert-IntegerValue (Get-Prop $Attempt 'repetition') "attempt #$Index repetition" 'CAMPAIGN_ATTEMPTS')
        Users           = [int] (Assert-IntegerValue (Get-Prop $Attempt 'users') "attempt #$Index users" 'CAMPAIGN_ATTEMPTS')
        Seconds         = [int] (Assert-IntegerValue (Get-Prop $Attempt 'seconds') "attempt #$Index seconds" 'CAMPAIGN_ATTEMPTS')
        RunId           = $runId
        ExitCode        = Assert-IntegerValue (Get-Prop $Attempt 'exitCode') "attempt #$Index exitCode" 'CAMPAIGN_ATTEMPTS'
        TimedOut        = Assert-BooleanValue (Get-Prop $Attempt 'timedOut') "attempt #$Index timedOut" 'CAMPAIGN_ATTEMPTS'
        CleanupVerified = Assert-BooleanValue (Get-Prop $Attempt 'cleanupVerified') "attempt #$Index cleanupVerified" 'CAMPAIGN_ATTEMPTS'
        EvidenceValid   = Assert-BooleanValue (Get-Prop $Attempt 'evidenceValid') "attempt #$Index evidenceValid" 'CAMPAIGN_ATTEMPTS'
        PerformancePassed = Assert-BooleanValue (Get-Prop $Attempt 'performancePassed') "attempt #$Index performancePassed" 'CAMPAIGN_ATTEMPTS'
        WindowTps       = Assert-NumberValue (Get-Prop $Attempt 'windowTps') "attempt #$Index windowTps" 'CAMPAIGN_ATTEMPTS'
        Submitted       = [int] (Assert-IntegerValue (Get-Prop $Attempt 'submitted') "attempt #$Index submitted" 'CAMPAIGN_ATTEMPTS')
        Successful      = [int] (Assert-IntegerValue (Get-Prop $Attempt 'successful') "attempt #$Index successful" 'CAMPAIGN_ATTEMPTS')
        InvalidIssues   = $issues
        Directory       = Get-AttemptDirectoryPath $Attempt $ArtifactRoot
    }
}

function Assert-MainAttemptProtocol {
    param($Attempt)
    if ($Attempt.ExitCode -ne 0) {
        Throw-Code 'CAMPAIGN_ATTEMPT_PROTOCOL' "runId '$($Attempt.RunId)' exitCode must be 0."
    }
    if ($Attempt.TimedOut) {
        Throw-Code 'CAMPAIGN_ATTEMPT_PROTOCOL' "runId '$($Attempt.RunId)' must not time out."
    }
    if (-not $Attempt.CleanupVerified) {
        Throw-Code 'CAMPAIGN_ATTEMPT_PROTOCOL' "runId '$($Attempt.RunId)' cleanupVerified must be true."
    }
    if (-not $Attempt.EvidenceValid) {
        Throw-Code 'CAMPAIGN_ATTEMPT_PROTOCOL' "runId '$($Attempt.RunId)' evidenceValid must be true."
    }
    if ($Attempt.InvalidIssues.Count -ne 0) {
        Throw-Code 'CAMPAIGN_ATTEMPT_PROTOCOL' "runId '$($Attempt.RunId)' carries invalid issues: $($Attempt.InvalidIssues -join ', ')."
    }
    if ($null -eq $Attempt.Directory) {
        Throw-Code 'CAMPAIGN_ATTEMPT_DIRECTORY' "runId '$($Attempt.RunId)' has no existing attempt directory."
    }
}

function Require-StringEqual {
    param($Actual, [string]$Expected, [string]$Label, [string]$RunId)
    if ($Actual -isnot [string] -or $Actual -cne $Expected) {
        Throw-Code 'CAMPAIGN_TAMPER' "runId '$RunId': $Label must equal '$Expected'."
    }
}

function Require-BooleanEqual {
    param($Actual, [bool]$Expected, [string]$Label, [string]$RunId)
    if ($Actual -isnot [bool] -or $Actual -ne $Expected) {
        Throw-Code 'CAMPAIGN_TAMPER' "runId '$RunId': $Label must be $($Expected.ToString().ToLowerInvariant())."
    }
}

function Require-BooleanTrue {
    param($Actual, [string]$Label, [string]$RunId)
    if ($Actual -isnot [bool] -or -not $Actual) {
        Throw-Code 'CAMPAIGN_TAMPER' "runId '$RunId': $Label must be true."
    }
}

function Require-IntegerEqual {
    param($Actual, [long]$Expected, [string]$Label, [string]$RunId)
    $value = Assert-IntegerValue $Actual $Label 'CAMPAIGN_TAMPER'
    if ($value -ne $Expected) {
        Throw-Code 'CAMPAIGN_TAMPER' "runId '$RunId': $Label is $value but expected $Expected."
    }
}

function Require-NumberClose {
    param($Actual, [double]$Expected, [string]$Label, [string]$RunId)
    $value = Assert-NumberValue $Actual $Label 'CAMPAIGN_TAMPER'
    if ([math]::Abs($value - $Expected) -ge 1e-6) {
        Throw-Code 'CAMPAIGN_TAMPER' "runId '$RunId': $Label is $value but expected $Expected (tolerance 1e-6)."
    }
}

function Read-IndexDocument {
    param([string]$Path, [string]$ArrayName)
    $document = Read-JsonObjectFile $Path 'CAMPAIGN_INDEX' 'CAMPAIGN_INDEX'
    $schemaVersion = Assert-IntegerValue (Get-Prop $document 'schemaVersion') 'index schemaVersion' 'CAMPAIGN_INDEX'
    if ($schemaVersion -ne 1) {
        Throw-Code 'CAMPAIGN_INDEX' "index '$Path' schemaVersion must be exactly 1."
    }
    $arrayProperty = $document.PSObject.Properties[$ArrayName]
    if ($null -eq $arrayProperty -or -not ($arrayProperty.Value -is [System.Array])) {
        Throw-Code 'CAMPAIGN_INDEX' "index '$Path' must carry a '$ArrayName' array."
    }
    return $document
}

function Get-InvalidClassification {
    param($InvalidIssues, [string]$Purpose, [bool]$CampaignStopped, [bool]$CampaignPublishable)
    if ($InvalidIssues.Count -gt 0) {
        foreach ($issue in $InvalidIssues) {
            if ([string] $issue -match 'CLEANUP') { return 'cleanup-unverified' }
        }
        foreach ($issue in $InvalidIssues) {
            if ([string] $issue -match 'EVIDENCE|BASELINE|MANIFEST|EXIT_SENTINEL|JSON') { return 'evidence-invalid' }
        }
        foreach ($issue in $InvalidIssues) {
            if ([string] $issue -match 'TIMED_OUT|TREE_KILL|RUNNER_EXIT') { return 'runner-failure' }
        }
        return 'harness-invalid'
    }
    if ($Purpose -cne 'Formal') { return $null }
    if ($CampaignStopped) { return 'campaign-stopped-early' }
    if (-not $CampaignPublishable) { return 'campaign-not-publishable' }
    return $null
}

function Get-EntryResultReason {
    param($InvalidIssues, [string]$Purpose, [bool]$Reportable, [bool]$CampaignStopped, [bool]$CampaignPublishable)
    if ($InvalidIssues.Count -gt 0) { return 'attempt-invalid-retained' }
    if ($Purpose -ceq 'Smoke') { return 'smoke-verification' }
    if ($Purpose -ceq 'Preflight') { return 'preflight-verification' }
    if ($Reportable) { return 'all-reportability-gates-passed' }
    if ($CampaignStopped) { return 'campaign-stopped-early' }
    if (-not $CampaignPublishable) { return 'campaign-not-publishable' }
    return 'formal-not-reportable'
}

function Get-InvalidReason {
    param($InvalidIssues, [string]$Purpose, [bool]$CampaignStopped, [bool]$CampaignPublishable, $PublicationRejection)
    if ($InvalidIssues.Count -gt 0) { return ($InvalidIssues -join ', ') }
    if ($Purpose -cne 'Formal') { return $null }
    if ($CampaignStopped) { return 'campaign stopped before all formal attempts completed' }
    if (-not $CampaignPublishable) {
        if ($PublicationRejection -is [string] -and -not [string]::IsNullOrWhiteSpace($PublicationRejection)) {
            return $PublicationRejection
        }
        return 'campaign is not publishable'
    }
    return $null
}

function Get-AttemptHash {
    param([string]$Directory, $AttemptRecord)
    $present = @()
    if ($null -ne $Directory) {
        foreach ($name in @('manifest.json', 'baseline.json', 'evidence.json', 'processes.json')) {
            $path = Join-Path $Directory $name
            if (Test-Path -LiteralPath $path -PathType Leaf) { $present += $path }
        }
    }
    if ($present.Count -gt 0) {
        try { return Get-CanonicalDocumentHash -Paths $present } catch { }
    }
    return Get-CanonicalDocumentHash -Fallback $AttemptRecord
}

function New-CapacityEntry {
    param($RunId, $Purpose, [int]$Repetition, [int]$Users, [int]$Seconds, [bool]$Reportable,
        $InvalidClassification, $InvalidReason, [string]$ResultReason, [string]$HashesSha256)
    return [ordered]@{
        runId                 = $RunId
        purpose               = $Purpose
        matrixRow             = 'B0'
        repetition            = $Repetition
        concurrentUsers       = $Users
        holdSeconds           = $Seconds
        stubLatencyMs         = 300
        workloadVersion       = $WorkloadVersion
        dryRun                = $false
        invalidClassification = $InvalidClassification
        invalidReason         = $InvalidReason
        reportable            = $Reportable
        resultReason          = $ResultReason
        artifactDirectory     = $RunId
        hashesSha256          = $HashesSha256
    }
}

function New-RetentionEntry {
    param($RunId, [bool]$Reportable, [bool]$RetainedRaw, $InvalidClassification,
        [string]$ResultReason, [string]$HashesSha256)
    return [ordered]@{
        runId                 = $RunId
        scenario              = 'ChatTurnCapacitySimulation'
        reportable            = $Reportable
        retainedRaw           = $RetainedRaw
        invalidClassification = $InvalidClassification
        resultReason          = $ResultReason
        artifactDirectory     = $RunId
        hashesSha256          = $HashesSha256
    }
}

function Update-IndexEntries {
    param($ExistingEntries, $NewEntries)
    $newMap = [ordered]@{}
    foreach ($entry in $NewEntries) {
        $runId = [string] $entry.runId
        if ($newMap.Contains($runId)) {
            Throw-Code 'CAMPAIGN_INDEX' "duplicate v4 runId '$runId' in the publication denominator."
        }
        $newMap[$runId] = $entry
    }
    $updated = New-Object System.Collections.Generic.List[object]
    $seen = @{}
    foreach ($existing in @($ExistingEntries)) {
        $runId = [string] (Get-Prop $existing 'runId')
        if ($runId -and $newMap.Contains($runId)) {
            $updated.Add($newMap[$runId])
            $seen[$runId] = $true
        } else {
            $updated.Add($existing)
        }
    }
    [string[]] $pending = @()
    foreach ($runId in $newMap.Keys) {
        if (-not $seen.ContainsKey([string] $runId)) { $pending += [string] $runId }
    }
    [Array]::Sort($pending, [System.StringComparer]::Ordinal)
    foreach ($runId in $pending) { $updated.Add($newMap[$runId]) }
    return , $updated.ToArray()
}

function Merge-TopLevel {
    param($ExistingDocument, $CoreDocument)
    $merged = [ordered]@{}
    foreach ($key in $CoreDocument.Keys) { $merged[$key] = $CoreDocument[$key] }
    foreach ($property in $ExistingDocument.PSObject.Properties) {
        if (-not $merged.Contains($property.Name)) { $merged[$property.Name] = $property.Value }
    }
    return $merged
}

function Write-TextFile {
    param([string]$Path, [string]$Text)
    $lfText = $Text -replace "`r`n", "`n"
    [System.IO.File]::WriteAllText($Path, $lfText, (New-Object System.Text.UTF8Encoding($false)))
}

function Format-JsonValue {
    param($Value, [int]$Depth = 0)
    if ($null -eq $Value) { return 'null' }
    if ($Value -is [bool]) { return $(if ($Value) { 'true' } else { 'false' }) }
    if ($Value -is [string]) { return ($Value | ConvertTo-Json -Compress) }
    if ($Value -is [int] -or $Value -is [long] -or $Value -is [double] -or $Value -is [decimal]) {
        return [System.Convert]::ToString($Value, [System.Globalization.CultureInfo]::InvariantCulture)
    }
    $indent = '  ' * $Depth
    $childIndent = '  ' * ($Depth + 1)
    if ($Value -is [System.Collections.IDictionary]) {
        if ($Value.Count -eq 0) { return '{}' }
        $pairs = New-Object System.Collections.Generic.List[string]
        foreach ($key in $Value.Keys) {
            $kJson = ([string]$key | ConvertTo-Json -Compress)
            $vJson = Format-JsonValue $Value[$key] ($Depth + 1)
            $pairs.Add("$childIndent${kJson}: $vJson")
        }
        return "{`n" + ($pairs -join ",`n") + "`n$indent}"
    }
    if ($Value -is [System.Collections.IEnumerable]) {
        $items = @($Value)
        if ($items.Count -eq 0) { return '[]' }
        $rendered = New-Object System.Collections.Generic.List[string]
        foreach ($item in $items) {
            $rendered.Add("$childIndent$(Format-JsonValue $item ($Depth + 1))")
        }
        return "[`n" + ($rendered -join ",`n") + "`n$indent]"
    }
    $props = @($Value.PSObject.Properties | Where-Object { $_.MemberType -in @('NoteProperty', 'Property') })
    if ($props.Count -eq 0) { return '{}' }
    $objPairs = New-Object System.Collections.Generic.List[string]
    foreach ($prop in $props) {
        $kJson = ($prop.Name | ConvertTo-Json -Compress)
        $vJson = Format-JsonValue $prop.Value ($Depth + 1)
        $objPairs.Add("$childIndent${kJson}: $vJson")
    }
    return "{`n" + ($objPairs -join ",`n") + "`n$indent}"
}

function Write-JsonDocument {
    param([string]$Path, $Document)
    $text = (Format-JsonValue $Document 0) -replace "`r`n", "`n"
    if (-not $text.EndsWith("`n")) { $text += "`n" }
    Write-TextFile $Path $text
}

function Get-FileSha256 {
    param([string]$Path)
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $stream = [System.IO.File]::OpenRead($Path)
        try { $hash = $sha.ComputeHash($stream) } finally { $stream.Dispose() }
    } finally {
        $sha.Dispose()
    }
    return ([System.BitConverter]::ToString($hash) -replace '-', '').ToLowerInvariant()
}

function Format-Number {
    param($Value, [int]$Digits = 6)
    if ($null -eq $Value) { return 'n/a' }
    return ([double] $Value).ToString('F' + $Digits, $Invariant)
}

function Format-Integer {
    param($Value)
    if ($null -eq $Value) { return 'n/a' }
    return ([long] $Value).ToString($Invariant)
}

function Format-Boolean {
    param($Value)
    if ($Value -eq $true) { return 'true' }
    return 'false'
}

function Format-MeanMs {
    param($Nanos, $Calls)
    if ($null -eq $Nanos -or $null -eq $Calls) { return 'n/a' }
    $count = [double] $Calls
    if ($count -le 0) { return 'n/a' }
    return (([double] $Nanos / $count) / 1000000.0).ToString('F3', $Invariant)
}

function Format-Cell {
    param($Value)
    if ($null -eq $Value) { return '' }
    return ([string] $Value) -replace '\|', '\|'
}

function Invoke-Validation {
    # ---- Campaign document -------------------------------------------------
    if (-not (Test-Path -LiteralPath $CampaignPath -PathType Leaf)) {
        Throw-Code 'CAMPAIGN_MISSING' "campaign '$CampaignPath' does not exist."
    }
    $campaign = Read-JsonObjectFile $CampaignPath 'CAMPAIGN_MISSING' 'CAMPAIGN_JSON'

    $schemaVersion = Assert-IntegerValue (Get-Prop $campaign 'schemaVersion') 'campaign.schemaVersion' 'CAMPAIGN_SCHEMA'
    if ($schemaVersion -ne 1) { Throw-Code 'CAMPAIGN_SCHEMA' 'campaign.schemaVersion must be exactly 1.' }
    $stage = Assert-StringValue (Get-Prop $campaign 'stage') 'campaign.stage' 'CAMPAIGN_STAGE'
    if ($stage -cne 'formal') { Throw-Code 'CAMPAIGN_STAGE' "campaign.stage must be 'formal' but is '$stage'." }
    $stoppedEarly = Assert-BooleanValue (Get-Prop $campaign 'stoppedEarly') 'campaign.stoppedEarly' 'CAMPAIGN_STOPPED'
    if ($stoppedEarly) { Throw-Code 'CAMPAIGN_STOPPED' 'campaign stopped early and cannot be published.' }
    $worktreeClean = Assert-BooleanValue (Get-Prop $campaign 'worktreeClean') 'campaign.worktreeClean' 'CAMPAIGN_WORKTREE'
    if (-not $worktreeClean) { Throw-Code 'CAMPAIGN_WORKTREE' 'campaign worktreeClean must be true.' }
    $publishable = Assert-BooleanValue (Get-Prop $campaign 'publishable') 'campaign.publishable' 'CAMPAIGN_PUBLISHABLE'
    if (-not $publishable) { Throw-Code 'CAMPAIGN_PUBLISHABLE' 'campaign.publishable must be true.' }

    $batchId = Assert-StringValue (Get-Prop $campaign 'batchId') 'campaign.batchId' 'CAMPAIGN_IDENTITY'
    $gitHead = Assert-HexValue (Get-Prop $campaign 'gitHead') 'campaign.gitHead' 'CAMPAIGN_IDENTITY' @(40)
    $jarSha256 = Assert-HexValue (Get-Prop $campaign 'jarSha256') 'campaign.jarSha256' 'CAMPAIGN_IDENTITY' @(64)
    $startedAt = ConvertTo-StableIsoString (Get-Prop $campaign 'startedAt') 'campaign.startedAt'
    $finishedAt = ConvertTo-StableIsoString (Get-Prop $campaign 'finishedAt') 'campaign.finishedAt'

    $attemptArray = Get-Prop $campaign 'attempts'
    if (-not ($attemptArray -is [System.Array]) -or $attemptArray.Count -ne 5) {
        Throw-Code 'CAMPAIGN_ATTEMPTS' 'campaign.attempts must contain exactly five attempts.'
    }

    $attempts = @()
    for ($index = 0; $index -lt $attemptArray.Count; $index++) {
        $attempts += Normalize-Attempt $attemptArray[$index] $index
    }

    $smoke = @($attempts | Where-Object { $_.Purpose -ceq 'Smoke' })
    $preflight = @($attempts | Where-Object { $_.Purpose -ceq 'Preflight' })
    $formal = @($attempts | Where-Object { $_.Purpose -ceq 'Formal' })
    if ($smoke.Count -ne 1 -or $preflight.Count -ne 1 -or $formal.Count -ne 3) {
        Throw-Code 'CAMPAIGN_ATTEMPT_PROTOCOL' 'campaign must contain exactly one Smoke, one Preflight and three Formal attempts.'
    }
    $smoke = $smoke[0]
    $preflight = $preflight[0]
    $formal = @($formal | Sort-Object Repetition)

    foreach ($attempt in $attempts) { Assert-MainAttemptProtocol $attempt }
    if ($smoke.Repetition -ne 1 -or $smoke.Users -ne 1 -or $smoke.Seconds -ne 60 -or
        $smoke.Submitted -ne 1 -or $smoke.Successful -ne 1 -or -not $smoke.PerformancePassed) {
        Throw-Code 'CAMPAIGN_ATTEMPT_PROTOCOL' "Smoke attempt '$($smoke.RunId)' must be one user, 60 seconds, one submitted and one successful turn."
    }
    if ($preflight.Repetition -ne 1 -or $preflight.Users -ne 5 -or $preflight.Seconds -ne 60) {
        Throw-Code 'CAMPAIGN_ATTEMPT_PROTOCOL' "Preflight attempt '$($preflight.RunId)' must be five users for 60 seconds at repetition 1."
    }
    if (($formal | ForEach-Object { $_.Repetition }) -join ',' -cne '1,2,3') {
        Throw-Code 'CAMPAIGN_ATTEMPT_PROTOCOL' 'Formal attempts must cover repetitions 1, 2 and 3 exactly once.'
    }
    foreach ($attempt in $formal) {
        if ($attempt.Users -ne 20 -or $attempt.Seconds -ne 300) {
            Throw-Code 'CAMPAIGN_ATTEMPT_PROTOCOL' "Formal attempt '$($attempt.RunId)' must be 20 users for 300 seconds."
        }
    }

    # ---- Independent publication verdict -----------------------------------
    $formalDirectories = @($formal | ForEach-Object { $_.Directory })
    try {
        $verdict = Assert-BaselinePublication -Directories $formalDirectories
    } catch {
        Throw-Code 'CAMPAIGN_PUBLICATION' $_.Exception.Message
    }

    # ---- Per-attempt artifact cross-verification ---------------------------
    $documentedAttempts = New-Object System.Collections.Generic.List[object]
    $sourceShas = New-Object System.Collections.Generic.List[string]
    foreach ($attempt in $attempts) {
        $runId = $attempt.RunId
        $manifest = Read-JsonObjectFile (Join-Path $attempt.Directory 'manifest.json') 'CAMPAIGN_ARTIFACT_MISSING' 'CAMPAIGN_ARTIFACT_JSON'
        $baseline = Read-JsonObjectFile (Join-Path $attempt.Directory 'baseline.json') 'CAMPAIGN_ARTIFACT_MISSING' 'CAMPAIGN_ARTIFACT_JSON'
        $evidence = Read-JsonObjectFile (Join-Path $attempt.Directory 'evidence.json') 'CAMPAIGN_ARTIFACT_MISSING' 'CAMPAIGN_ARTIFACT_JSON'
        $processes = Read-JsonObjectFile (Join-Path $attempt.Directory 'processes.json') 'CAMPAIGN_ARTIFACT_MISSING' 'CAMPAIGN_ARTIFACT_JSON'

        Require-StringEqual (Get-Prop $manifest 'batchId') $batchId 'manifest.batchId' $runId
        Require-StringEqual (Get-Prop $baseline 'batchId') $batchId 'baseline.batchId' $runId
        Require-StringEqual (Get-Prop $manifest 'runId') $runId 'manifest.runId' $runId
        Require-StringEqual (Get-Prop $baseline 'runId') $runId 'baseline.runId' $runId
        Require-StringEqual (Get-Prop $manifest 'purpose') $attempt.Purpose 'manifest.purpose' $runId
        Require-StringEqual (Get-Prop $baseline 'purpose') $attempt.Purpose 'baseline.purpose' $runId
        Require-StringEqual (Get-Prop $evidence 'purpose') $attempt.Purpose 'evidence.purpose' $runId
        Require-StringEqual (Get-Prop $manifest 'workloadVersion') $WorkloadVersion 'manifest.workloadVersion' $runId
        Require-StringEqual (Get-Prop $evidence 'workloadVersion') $WorkloadVersion 'evidence.workloadVersion' $runId
        Require-StringEqual (Get-NestedProp $manifest @('git', 'commit')) $gitHead 'manifest.git.commit' $runId
        Require-BooleanEqual (Get-NestedProp $manifest @('git', 'dirty')) $false 'manifest.git.dirty' $runId
        Require-StringEqual (Get-Prop $manifest 'jarSha256') $jarSha256 'manifest.jarSha256' $runId
        Require-StringEqual (Get-Prop $baseline 'jarSha256') $jarSha256 'baseline.jarSha256' $runId

        $manifestSource = Assert-HexValue (Get-Prop $manifest 'sourceSha') 'manifest.sourceSha' 'CAMPAIGN_TAMPER' @(64)
        Require-StringEqual (Get-Prop $baseline 'sourceSha') $manifestSource 'baseline.sourceSha' $runId
        $sourceShas.Add($manifestSource)

        Require-BooleanTrue (Get-Prop $processes 'cleanupVerified') 'processes.cleanupVerified' $runId
        Require-BooleanTrue (Get-NestedProp $manifest @('outcome', 'cleanupVerified')) 'manifest.outcome.cleanupVerified' $runId
        Require-BooleanTrue (Get-Prop $baseline 'cleanupVerified') 'baseline.cleanupVerified' $runId
        Require-BooleanTrue (Get-Prop $evidence 'reconciled') 'evidence.reconciled' $runId
        Require-IntegerEqual (Get-Prop $evidence 'setupFailed') 0 'evidence.setupFailed' $runId
        Require-BooleanTrue (Get-NestedProp $evidence @('resources', 'drained')) 'evidence.resources.drained' $runId
        Require-IntegerEqual (Get-NestedProp $evidence @('resources', 'finalReady')) 0 'evidence.resources.finalReady' $runId
        Require-IntegerEqual (Get-NestedProp $evidence @('resources', 'finalUnacknowledged')) 0 'evidence.resources.finalUnacknowledged' $runId
        Require-IntegerEqual (Get-NestedProp $evidence @('resources', 'finalPermits')) 0 'evidence.resources.finalPermits' $runId
        Require-IntegerEqual (Get-NestedProp $evidence @('resources', 'finalPendingOutbox')) 0 'evidence.resources.finalPendingOutbox' $runId
        Require-BooleanTrue (Get-NestedProp $evidence @('resources', 'retentionCoversRun')) 'evidence.resources.retentionCoversRun' $runId

        Require-IntegerEqual (Get-Prop $evidence 'submitted') $attempt.Submitted 'evidence.submitted' $runId
        Require-IntegerEqual (Get-Prop $baseline 'submitted') $attempt.Submitted 'baseline.submitted' $runId
        Require-IntegerEqual (Get-Prop $evidence 'successful') $attempt.Successful 'evidence.successful' $runId
        Require-IntegerEqual (Get-Prop $baseline 'successful') $attempt.Successful 'baseline.successful' $runId
        Require-BooleanEqual (Get-Prop $evidence 'performancePassed') $attempt.PerformancePassed 'evidence.performancePassed' $runId
        Require-BooleanEqual (Get-Prop $baseline 'performancePassed') $attempt.PerformancePassed 'baseline.performancePassed' $runId
        Require-NumberClose (Get-Prop $evidence 'windowTps') $attempt.WindowTps 'evidence.windowTps' $runId
        Require-NumberClose (Get-Prop $baseline 'windowTps') $attempt.WindowTps 'baseline.windowTps' $runId

        $documentedAttempts.Add([pscustomobject]@{
            Normalized = $attempt
            Manifest   = $manifest
            Baseline   = $baseline
            Evidence   = $evidence
            Processes  = $processes
        })
    }
    if ((@($sourceShas.ToArray() | Sort-Object -Unique)).Count -ne 1) {
        Throw-Code 'CAMPAIGN_TAMPER' 'the five attempts do not share one sourceSha.'
    }

    # ---- Campaign summary must equal the independent verdict ---------------
    $campaignMedian = Assert-NumberValue (Get-Prop $campaign 'medianWindowTps') 'campaign.medianWindowTps' 'CAMPAIGN_SUMMARY'
    $campaignMin = Assert-NumberValue (Get-Prop $campaign 'minWindowTps') 'campaign.minWindowTps' 'CAMPAIGN_SUMMARY'
    $campaignMax = Assert-NumberValue (Get-Prop $campaign 'maxWindowTps') 'campaign.maxWindowTps' 'CAMPAIGN_SUMMARY'
    $campaignAllPassed = Assert-BooleanValue (Get-Prop $campaign 'allPerformancePassed') 'campaign.allPerformancePassed' 'CAMPAIGN_SUMMARY'
    if ([math]::Abs($campaignMedian - [double] $verdict.median) -gt 1e-9) {
        Throw-Code 'CAMPAIGN_SUMMARY' "campaign.medianWindowTps ($campaignMedian) does not match the verified verdict ($($verdict.median))."
    }
    if ([math]::Abs($campaignMin - [double] $verdict.min) -gt 1e-9) {
        Throw-Code 'CAMPAIGN_SUMMARY' "campaign.minWindowTps ($campaignMin) does not match the verified verdict ($($verdict.min))."
    }
    if ([math]::Abs($campaignMax - [double] $verdict.max) -gt 1e-9) {
        Throw-Code 'CAMPAIGN_SUMMARY' "campaign.maxWindowTps ($campaignMax) does not match the verified verdict ($($verdict.max))."
    }
    if ($campaignAllPassed -ne [bool] $verdict.allPerformancePassed) {
        Throw-Code 'CAMPAIGN_SUMMARY' 'campaign.allPerformancePassed does not match the verified verdict.'
    }

    # ---- Tracked index preconditions --------------------------------------
    $resolvedIndex = [System.IO.Path]::GetFullPath($IndexPath)
    $resolvedRetention = [System.IO.Path]::GetFullPath($RetentionIndexPath)
    if ($resolvedIndex -ieq $resolvedRetention) {
        Throw-Code 'CAMPAIGN_INDEX' 'capacity and retention index paths must be different files.'
    }
    $capacityIndex = Read-IndexDocument $resolvedIndex 'attempts'
    $retentionIndex = Read-IndexDocument $resolvedRetention 'runs'

    return [pscustomobject]@{
        Campaign          = $campaign
        Attempts          = $attempts
        Documented        = $documentedAttempts
        Verdict           = $verdict
        BatchId           = $batchId
        GitHead           = $gitHead
        JarSha256         = $jarSha256
        SourceSha         = [string] $sourceShas[0]
        StartedAt         = $startedAt
        FinishedAt        = $finishedAt
        CapacityIndex     = $capacityIndex
        RetentionIndex    = $retentionIndex
        IndexPath         = $resolvedIndex
        RetentionPath     = $resolvedRetention
    }
}

function Invoke-Publication {
    param($Validated)

    $campaignRoot = (Resolve-Path -LiteralPath $ArtifactRoot).Path

    # ---- Build the deterministic v4 denominator ---------------------------
    $newCapacityEntries = @()
    $newRetentionEntries = @()
    $entryMap = @{}

    $mainAttempts = $Validated.Attempts
    foreach ($attempt in $mainAttempts) {
        $reportable = $attempt.Purpose -ceq 'Formal'
        $classification = Get-InvalidClassification @() $attempt.Purpose $false $true
        $reason = Get-EntryResultReason @() $attempt.Purpose $reportable $false $true
        $invalidReason = Get-InvalidReason @() $attempt.Purpose $false $true $null
        $hash = Get-AttemptHash $attempt.Directory $attempt.Raw
        $retainedRaw = [bool] (Test-Path -LiteralPath (Join-Path $campaignRoot $attempt.RunId) -PathType Container)
        $newCapacityEntries += New-CapacityEntry $attempt.RunId $attempt.Purpose $attempt.Repetition `
            $attempt.Users $attempt.Seconds $reportable $classification $invalidReason $reason $hash
        $newRetentionEntries += New-RetentionEntry $attempt.RunId $reportable $retainedRaw $classification $reason $hash
        $entryMap[$attempt.RunId] = $true
    }

    [string[]] $campaignFiles = @(Get-ChildItem -LiteralPath $campaignRoot -Filter 'baseline-campaign-*.json' -File |
        ForEach-Object { $_.FullName })
    [Array]::Sort($campaignFiles, [System.StringComparer]::Ordinal)
    $mainResolved = (Resolve-Path -LiteralPath $CampaignPath).Path

    foreach ($campaignFile in $campaignFiles) {
        if ($campaignFile -ieq $mainResolved) { continue }
        $sibling = Read-JsonObjectFile $campaignFile 'CAMPAIGN_SIBLING' 'CAMPAIGN_SIBLING'
        $siblingStage = [string] (Get-Prop $sibling 'stage')
        $siblingPublishable = (Get-Prop $sibling 'publishable') -eq $true
        $siblingStopped = (Get-Prop $sibling 'stoppedEarly') -eq $true
        $siblingRejection = Get-Prop $sibling 'publicationRejection'
        $siblingAttempts = Get-Prop $sibling 'attempts'
        if (-not ($siblingAttempts -is [System.Array])) {
            Throw-Code 'CAMPAIGN_SIBLING' "campaign '$campaignFile' must carry an attempts array."
        }
        foreach ($attempt in $siblingAttempts) {
            $runId = Get-Prop $attempt 'runId'
            if ($runId -isnot [string] -or [string]::IsNullOrWhiteSpace($runId)) { continue }
            if ($entryMap.ContainsKey($runId)) {
                Throw-Code 'CAMPAIGN_SIBLING' "runId '$runId' appears in more than one campaign file."
            }
            $purpose = Assert-StringValue (Get-Prop $attempt 'purpose') "attempt '$runId' purpose" 'CAMPAIGN_SIBLING'
            if ($purpose -cne 'Smoke' -and $purpose -cne 'Preflight' -and $purpose -cne 'Formal') {
                Throw-Code 'CAMPAIGN_SIBLING' "attempt '$runId' has an unknown purpose '$purpose'."
            }
            $repetition = [int] (Assert-IntegerValue (Get-Prop $attempt 'repetition') "attempt '$runId' repetition" 'CAMPAIGN_SIBLING')
            $users = [int] (Assert-IntegerValue (Get-Prop $attempt 'users') "attempt '$runId' users" 'CAMPAIGN_SIBLING')
            $seconds = [int] (Assert-IntegerValue (Get-Prop $attempt 'seconds') "attempt '$runId' seconds" 'CAMPAIGN_SIBLING')
            $issues = Get-IssueList (Get-Prop $attempt 'invalidIssues')
            $directory = Get-AttemptDirectoryPath $attempt $campaignRoot
            $reportable = ($purpose -ceq 'Formal') -and $siblingPublishable -and
                (-not $siblingStopped) -and ($siblingStage -ceq 'formal') -and ($issues.Count -eq 0)
            $classification = Get-InvalidClassification $issues $purpose $siblingStopped $siblingPublishable
            $reason = Get-EntryResultReason $issues $purpose $reportable $siblingStopped $siblingPublishable
            $invalidReason = Get-InvalidReason $issues $purpose $siblingStopped $siblingPublishable $siblingRejection
            $hash = Get-AttemptHash $directory $attempt
            $retainedRaw = [bool] (Test-Path -LiteralPath (Join-Path $campaignRoot $runId) -PathType Container)
            $newCapacityEntries += New-CapacityEntry $runId $purpose $repetition $users $seconds `
                $reportable $classification $invalidReason $reason $hash
            $newRetentionEntries += New-RetentionEntry $runId $reportable $retainedRaw `
                $classification $reason $hash
            $entryMap[$runId] = $true
        }
    }

    # ---- Write the capacity index, then bind the retention index to it -----
    $capacityEntries = Update-IndexEntries $Validated.CapacityIndex.attempts $newCapacityEntries
    $capacityCore = [ordered]@{
        schemaVersion = 1
        generatedAt   = $Validated.FinishedAt
        attempts      = $capacityEntries
    }
    $capacityDocument = Merge-TopLevel $Validated.CapacityIndex $capacityCore
    Write-JsonDocument $Validated.IndexPath $capacityDocument
    $capacitySha = Get-FileSha256 $Validated.IndexPath

    $retentionEntries = Update-IndexEntries $Validated.RetentionIndex.runs $newRetentionEntries
    $retentionCore = [ordered]@{
        schemaVersion              = 1
        generatedAt                = $Validated.FinishedAt
        capacityAttemptIndexSha256 = $capacitySha
        runs                       = $retentionEntries
    }
    $retentionDocument = Merge-TopLevel $Validated.RetentionIndex $retentionCore
    Write-JsonDocument $Validated.RetentionPath $retentionDocument
    $retentionSha = Get-FileSha256 $Validated.RetentionPath

    # ---- Report ------------------------------------------------------------
    $formalData = @($Validated.Documented | Where-Object { $_.Normalized.Purpose -ceq 'Formal' } |
        Sort-Object { $_.Normalized.Repetition })
    $verificationData = @($Validated.Documented | Where-Object { $_.Normalized.Purpose -cne 'Formal' })
    $machine = Get-Prop $formalData[0].Manifest 'machine'
    $config = Get-Prop $formalData[0].Baseline 'config'

    $lines = New-Object System.Collections.Generic.List[string]
    $lines.Add('# Baseline v4 B0 - Independent Publication')
    $lines.Add('')
    $lines.Add('Independent `single-turn-closed-v4` formal B0 publication. `BENCHMARK_RESULTS.md` is')
    $lines.Add('historical v3 evidence, preserved read-only and never used as a baseline here.')
    $lines.Add('')
    $lines.Add('## Campaign identity')
    $lines.Add('')
    $lines.Add('| Field | Value |')
    $lines.Add('| --- | --- |')
    $lines.Add(('| Batch ID | `{0}` |' -f $Validated.BatchId))
    $lines.Add(('| Workload version | `{0}` |' -f $WorkloadVersion))
    $lines.Add(('| Git HEAD | `{0}` |' -f $Validated.GitHead))
    $lines.Add(('| Source SHA-256 | `{0}` |' -f $Validated.SourceSha))
    $lines.Add(('| JAR SHA-256 | `{0}` |' -f $Validated.JarSha256))
    $lines.Add("| Started (UTC) | $($Validated.StartedAt) |")
    $lines.Add("| Finished (UTC) | $($Validated.FinishedAt) |")
    $lines.Add("| Machine | $([string](Get-Prop $machine 'logicalProcessorCount')) logical processors, $([string](Get-Prop $machine 'totalPhysicalMemoryBytes')) bytes RAM, OS $([string](Get-Prop $machine 'osVersion')) |")
    $lines.Add("| Effective B0 config | concurrency $([string](Get-Prop $config 'agentConcurrency')), prefetch $([string](Get-Prop $config 'agentPrefetch')), Hikari $([string](Get-Prop $config 'hikariMaximumPoolSize')), outbox $([string](Get-Prop $config 'outboxPollIntervalMs')) ms/$([string](Get-Prop $config 'outboxBatchSize')), stub TTFT $([string](Get-Prop $config 'mockTtftMs')) ms / total $([string](Get-Prop $config 'mockStreamTotalMs')) ms, entry limiter off, agent-run limiter off |")
    $lines.Add('')
    $lines.Add('## Formal B0 summary (three repetitions)')
    $lines.Add('')
    $lines.Add('| Metric | Value |')
    $lines.Add('| --- | --- |')
    $lines.Add("| Median window TPS | $(Format-Number $Validated.Verdict.median 6) |")
    $lines.Add("| Min window TPS | $(Format-Number $Validated.Verdict.min 6) |")
    $lines.Add("| Max window TPS | $(Format-Number $Validated.Verdict.max 6) |")
    $lines.Add("| All performance gates passed | $(Format-Boolean $Validated.Verdict.allPerformancePassed) |")
    $verdictText = if ($Validated.Verdict.allPerformancePassed) {
        'PASS - all three formal repetitions met the frozen performance gates.'
    } else {
        'FAIL - at least one formal repetition missed a performance gate; the run remains reportable but no compliance claim is made.'
    }
    $lines.Add("| Compliance verdict | $verdictText |")
    $lines.Add('')
    $lines.Add('The median and range cover the three formal 20-user / 300-second repetitions only.')
    $lines.Add('Smoke and Preflight are verification attempts and are excluded from these statistics.')
    $lines.Add('')
    $lines.Add('## Formal reconciliation and throughput')
    $lines.Add('')
    $lines.Add('| Rep | runId | submitted | successful | terminalFailed | deliveryFailed | durableSuccessful | timedOut | interrupted | finalInFlight | setupFailed | completionRatio | koPercent | windowTps | tailCompleted | HTTP P50/P95/P99 ms | First-Text P50/P95/P99 ms | Done P50/P95/P99 ms |')
    $lines.Add('| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- | --- |')
    foreach ($item in $formalData) {
        $e = $item.Evidence
        $http = Get-NestedProp $e @('percentiles', 'http')
        $first = Get-NestedProp $e @('percentiles', 'firstText')
        $done = Get-NestedProp $e @('percentiles', 'done')
        $lines.Add('| ' + $item.Normalized.Repetition +
            ' | `' + (Format-Cell $item.Normalized.RunId) +
            '` | ' + (Format-Integer (Get-Prop $e 'submitted')) +
            ' | ' + (Format-Integer (Get-Prop $e 'successful')) +
            ' | ' + (Format-Integer (Get-Prop $e 'terminalFailed')) +
            ' | ' + (Format-Integer (Get-Prop $e 'deliveryFailed')) +
            ' | ' + (Format-Integer (Get-Prop $e 'durableSuccessful')) +
            ' | ' + (Format-Integer (Get-Prop $e 'timedOut')) +
            ' | ' + (Format-Integer (Get-Prop $e 'interrupted')) +
            ' | ' + (Format-Integer (Get-Prop $e 'finalInFlight')) +
            ' | ' + (Format-Integer (Get-Prop $e 'setupFailed')) +
            ' | ' + (Format-Number (Get-Prop $e 'completionRatio') 6) +
            ' | ' + (Format-Number (Get-Prop $e 'koPercent') 3) +
            ' | ' + (Format-Number (Get-Prop $e 'windowTps') 6) +
            ' | ' + (Format-Integer (Get-Prop $e 'tailCompleted')) +
            ' | ' + (Format-Integer (Get-Prop $http 'p50')) + '/' + (Format-Integer (Get-Prop $http 'p95')) + '/' + (Format-Integer (Get-Prop $http 'p99')) +
            ' | ' + (Format-Integer (Get-Prop $first 'p50')) + '/' + (Format-Integer (Get-Prop $first 'p95')) + '/' + (Format-Integer (Get-Prop $first 'p99')) +
            ' | ' + (Format-Integer (Get-Prop $done 'p50')) + '/' + (Format-Integer (Get-Prop $done 'p95')) + '/' + (Format-Integer (Get-Prop $done 'p99')) +
            ' |')
    }
    $lines.Add('')
    $lines.Add('## Formal resources and model-stage work')
    $lines.Add('')
    $lines.Add('| Rep | runId | poolPeakActive/max | poolPeakPending | backendCpuMs | backendCpuMsPerSecond | peakBackendWorkingSetBytes | minAvailableMemoryBytes | finalReady/finalUnacknowledged | finalPermits | finalPendingOutbox | planner/decision/final calls | mean planner ms | mean final ms |')
    $lines.Add('| ---: | --- | --- | ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | --- | ---: | ---: |')
    foreach ($item in $formalData) {
        $r = Get-Prop $item.Evidence 'resources'
        $poolPeak = Get-Prop $r 'poolPeakActive'
        $poolMax = Get-Prop $r 'hikariMaximumPoolSize'
        $plannerCalls = Get-Prop $r 'plannerCalls'
        $finalCalls = Get-Prop $r 'finalCalls'
        $lines.Add('| ' + $item.Normalized.Repetition +
            ' | `' + (Format-Cell $item.Normalized.RunId) +
            '` | ' + (Format-Integer $poolPeak) + '/' + (Format-Integer $poolMax) +
            ' | ' + (Format-Integer (Get-Prop $r 'poolPeakPending')) +
            ' | ' + (Format-Integer (Get-Prop $r 'backendCpuMs')) +
            ' | ' + (Format-Number (Get-Prop $r 'backendCpuMsPerSecond') 3) +
            ' | ' + (Format-Integer (Get-Prop $r 'peakBackendWorkingSetBytes')) +
            ' | ' + (Format-Integer (Get-Prop $r 'minAvailableMemoryBytes')) +
            ' | ' + (Format-Integer (Get-Prop $r 'finalReady')) + '/' + (Format-Integer (Get-Prop $r 'finalUnacknowledged')) +
            ' | ' + (Format-Integer (Get-Prop $r 'finalPermits')) +
            ' | ' + (Format-Integer (Get-Prop $r 'finalPendingOutbox')) +
            ' | ' + (Format-Integer $plannerCalls) + '/' + (Format-Integer (Get-Prop $r 'decisionCalls')) + '/' + (Format-Integer $finalCalls) +
            ' | ' + (Format-MeanMs (Get-Prop $r 'plannerNanos') $plannerCalls) +
            ' | ' + (Format-MeanMs (Get-Prop $r 'finalNanos') $finalCalls) +
            ' |')
    }
    $lines.Add('')
    $lines.Add('## Smoke and Preflight verification (excluded from the formal median and range)')
    $lines.Add('')
    $lines.Add('| Purpose | runId | submitted | successful | windowTps | terminalFailed | deliveryFailed | durableSuccessful | completionRatio | cleanupVerified | evidenceValid | reconciled |')
    $lines.Add('| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- | --- |')
    foreach ($item in $verificationData) {
        $e = $item.Evidence
        $lines.Add('| ' + $item.Normalized.Purpose +
            ' | `' + (Format-Cell $item.Normalized.RunId) +
            '` | ' + (Format-Integer (Get-Prop $e 'submitted')) +
            ' | ' + (Format-Integer (Get-Prop $e 'successful')) +
            ' | ' + (Format-Number (Get-Prop $e 'windowTps') 6) +
            ' | ' + (Format-Integer (Get-Prop $e 'terminalFailed')) +
            ' | ' + (Format-Integer (Get-Prop $e 'deliveryFailed')) +
            ' | ' + (Format-Integer (Get-Prop $e 'durableSuccessful')) +
            ' | ' + (Format-Number (Get-Prop $e 'completionRatio') 6) +
            ' | ' + (Format-Boolean (Get-Prop $item.Processes 'cleanupVerified')) +
            ' | ' + (Format-Boolean (Get-Prop $item.Baseline 'evidenceValid')) +
            ' | ' + (Format-Boolean (Get-Prop $e 'reconciled')) +
            ' |')
    }
    $lines.Add('')
    $lines.Add('## Tracked v4 denominator')
    $lines.Add('')
    $lines.Add('Failed, aborted and preflight attempts stay in the tracked denominator so the')
    $lines.Add('publication record cannot silently drop them (PK-022).')
    $lines.Add('')
    $lines.Add('| runId | purpose | reportable | resultReason | invalidClassification | invalidReason |')
    $lines.Add('| --- | --- | --- | --- | --- | --- |')
    [string[]] $denominatorOrder = @($newCapacityEntries | ForEach-Object { [string] $_.runId })
    [Array]::Sort($denominatorOrder, [System.StringComparer]::Ordinal)
    $denominatorByRunId = @{}
    foreach ($entry in $newCapacityEntries) { $denominatorByRunId[[string] $entry.runId] = $entry }
    foreach ($runId in $denominatorOrder) {
        $entry = $denominatorByRunId[$runId]
        $lines.Add('| `' + (Format-Cell $entry.runId) + '` | ' + (Format-Cell $entry.purpose) +
            ' | ' + (Format-Boolean $entry.reportable) +
            ' | ' + (Format-Cell $entry.resultReason) +
            ' | ' + (Format-Cell $entry.invalidClassification) +
            ' | ' + (Format-Cell $entry.invalidReason) + ' |')
    }
    $lines.Add('')
    $lines.Add('## Limitations')
    $lines.Add('')
    $lines.Add('- PK-013: this is application-path capacity from a synthetic in-process model stub;')
    $lines.Add('  it bypasses routing fallback, provider SSE and circuit state and is not routing evidence.')
    $lines.Add('- PK-014: synthetic stub latency is not real-provider throughput. The load generator,')
    $lines.Add('  backend and infrastructure are co-located; RabbitMQ ready and unacknowledged counts')
    $lines.Add('  are reported separately and both must be zero at settlement.')
    $lines.Add('- PK-015: both limiter layers are disabled for B0. These values are not limiter')
    $lines.Add('  throughput and must not be quoted as production capacity.')
    $lines.Add('- PK-018: metadata-only provider events can be first-packet signals; the routing fixture,')
    $lines.Add('  not this publication, owns NO_CONTENT modeling.')
    $lines.Add('- PK-019: capacity and resilience profiles are mutually exclusive authorities; this report')
    $lines.Add('  is capacity evidence only.')
    $lines.Add('- BP-D11: `deliveryFailed` is a `terminalFailed` subset (DONE_WITHOUT_CONTENT). A durable')
    $lines.Add('  database SUCCESS alone does not prove the client received content; delivery failures')
    $lines.Add('  never count as success, throughput or successful latency.')
    $lines.Add('- Historical `BENCHMARK_RESULTS.md` is preserved read-only. Its v3 success verdicts')
    $lines.Add('  cannot establish completed-turn performance and are not a baseline.')
    $lines.Add('')
    $lines.Add('## Tracked index integrity')
    $lines.Add('')
    $lines.Add('| File | SHA-256 | Verification |')
    $lines.Add('| --- | --- | --- |')
    $lines.Add(('| `CAPACITY_RUN_INDEX.json` | `{0}` | exact file bytes after UTF-8 (no BOM) LF write |' -f $capacitySha))
    $lines.Add(('| `ARTIFACT_RETENTION_INDEX.json` | `{0}` | exact file bytes; its capacityAttemptIndexSha256 equals the capacity index hash |' -f $retentionSha))
    $lines.Add('')
    $lines.Add('Both hashes are recomputed from the written file bytes. `generatedAt` is the campaign')
    $lines.Add('`finishedAt`, never the wall clock, and v4 entries are sorted by `runId`, so repeating')
    $lines.Add('publication produces byte-for-byte identical files. Existing historical entries keep')
    $lines.Add('their original order and values.')
    $lines.Add('')

    $reportText = ($lines.ToArray() -join "`n")
    if (-not $reportText.EndsWith("`n")) { $reportText += "`n" }
    Write-TextFile $ReportPath $reportText

    Write-Output ("BASELINE_V4_PUBLISHED batchId=$($Validated.BatchId) indexSha256=$capacitySha retentionSha256=$retentionSha")
}

$validated = Invoke-Validation
Invoke-Publication $validated