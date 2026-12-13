param(
    [string]$ArtifactRoot = (Join-Path $PSScriptRoot '..\artifacts'),
    [string]$SummaryPath = (Join-Path $PSScriptRoot '..\BENCHMARK_RESULTS.md'),
    [string]$IndexPath = (Join-Path $PSScriptRoot '..\CAPACITY_RUN_INDEX.json'),
    [string]$HistoryIndexPath = (Join-Path $PSScriptRoot '..\ARTIFACT_RETENTION_INDEX.json')
)

$ErrorActionPreference = 'Stop'

throw 'Legacy v3 publication disabled because the SSE check can accept intermediate events. Preserve the historical report and both indexes.'
