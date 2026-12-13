$ErrorActionPreference = 'Stop'
$publisher = Join-Path $PSScriptRoot 'publish-capacity-results.ps1'

foreach ($requiredParameter in @('ArtifactRoot', 'SummaryPath', 'IndexPath', 'HistoryIndexPath')) {
    if ((Get-Command -Name $publisher).Parameters.Keys -notcontains $requiredParameter) {
        throw "Retired publisher dropped the legacy parameter surface: $requiredParameter."
    }
}

if ((Get-Content -Raw -LiteralPath $publisher) -match '(?i)\b(Set-Content|Add-Content|Out-File|New-Item|Remove-Item|Move-Item|Copy-Item|Invoke-Expression)\b') {
    throw 'Retired publisher still contains a mutating command.'
}

$sentinel = [byte[]](178, 205, 171, 190, 221, 238, 255, 254, 1, 2, 3, 253)
$workspace = Join-Path $env:TEMP ('chatagent-legacy-publication-' + [guid]::NewGuid().ToString('N'))

function Get-WorkspaceSnapshot([string]$Root) {
    @(Get-ChildItem -LiteralPath $Root -Recurse -Force -File |
        ForEach-Object { [pscustomobject]@{
            Name = $_.FullName.Substring($Root.Length)
            Hash = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash
        } } | Sort-Object Name | ForEach-Object { "$($_.Name)|$($_.Hash)" })
}

try {
    $artifactRoot = Join-Path $workspace 'artifacts'
    New-Item -ItemType Directory -Path $artifactRoot -Force | Out-Null
    $summary = Join-Path $workspace 'BENCHMARK_RESULTS.md'
    $index = Join-Path $workspace 'CAPACITY_RUN_INDEX.json'
    $history = Join-Path $workspace 'ARTIFACT_RETENTION_INDEX.json'
    $missingSummary = Join-Path $workspace 'deep\nested\NEW_BENCHMARK_RESULTS.md'
    [System.IO.File]::WriteAllBytes($summary, $sentinel)
    [System.IO.File]::WriteAllBytes($index, $sentinel)
    [System.IO.File]::WriteAllBytes($history, $sentinel)
    $before = Get-WorkspaceSnapshot $workspace

    $rejections = 0
    foreach ($call in @(
        @{ Summary = $summary; Index = $index; History = $history },
        @{ Summary = $missingSummary; Index = $missingSummary; History = $missingSummary }
    )) {
        try {
            & $publisher -ArtifactRoot $artifactRoot -SummaryPath $call.Summary `
                -IndexPath $call.Index -HistoryIndexPath $call.History
            throw 'Retired publisher completed instead of failing closed.'
        } catch {
            if ($_.Exception.Message -notlike 'Legacy v3 publication disabled*') { throw }
            $rejections++
        }
    }
    if ($rejections -ne 2) { throw 'Retired publisher did not reject every explicitly targeted invocation.' }
    if (Test-Path -LiteralPath $missingSummary) { throw 'Retired publisher created a report path that did not exist.' }
    if (((Get-WorkspaceSnapshot $workspace) -join "`n") -ne ($before -join "`n")) {
        throw 'Retired publisher mutated the temp workspace.'
    }
    foreach ($target in @($summary, $index, $history)) {
        $after = [System.IO.File]::ReadAllBytes($target)
        if ($after.Length -ne $sentinel.Length) { throw "Archived sentinel was rewritten at $target." }
        for ($i = 0; $i -lt $sentinel.Length; $i++) {
            if ($after[$i] -ne $sentinel[$i]) { throw "Archived sentinel was rewritten at $target." }
        }
    }
} finally {
    $resolved = [System.IO.Path]::GetFullPath($workspace)
    if (-not $resolved.StartsWith([System.IO.Path]::GetFullPath($env:TEMP) + [System.IO.Path]::DirectorySeparatorChar,
            [System.StringComparison]::OrdinalIgnoreCase)) {
        throw 'Refusing to clean a legacy-publication test path outside the OS temp directory.'
    }
    Remove-Item -LiteralPath $resolved -Recurse -Force
}

Write-Output 'LEGACY_PUBLICATION_PASS'
