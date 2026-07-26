param(
    [ValidateSet('Before', 'After')]
    [string]$Mode = 'Before',
    [string]$MilvusEndpoint = 'http://127.0.0.1:19530'
)

$ErrorActionPreference = 'Stop'
$repositoryRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$policyModule = Join-Path $PSScriptRoot 'MilvusResetTargetPolicy.psm1'
$applicationYaml = Join-Path $repositoryRoot 'chatagent\bootstrap\src\main\resources\application.yaml'
$composeYaml = Join-Path $repositoryRoot 'docker\compose.yaml'
$expectedCollections = @(
    'chat_file_parent_child_v2',
    'chat_knowledge_parent_child_v2',
    'chat_user_memory'
)
Import-Module -Name $policyModule -Force
Assert-ExactLocalMilvusEndpoint -Endpoint $MilvusEndpoint | Out-Null

if (-not (Test-Path -LiteralPath $applicationYaml) -or -not (Test-Path -LiteralPath $composeYaml)) {
    throw 'Cutover verifier must run from the ChatAgent repository layout.'
}

$composeProject = Select-String -LiteralPath $composeYaml -Pattern '^name:\s*chatagent\s*$'
if ($null -eq $composeProject) {
    throw 'docker/compose.yaml does not declare the exact project name chatagent.'
}

$applicationText = Get-Content -LiteralPath $applicationYaml -Raw
foreach ($collection in $expectedCollections) {
    if (-not $applicationText.Contains($collection)) {
        throw "Configured collection is missing from application.yaml: $collection"
    }
}

$listBody = @{ dbName = 'default' } | ConvertTo-Json -Compress
$response = Invoke-RestMethod -Method Post `
    -Uri "$MilvusEndpoint/v2/vectordb/collections/list" `
    -ContentType 'application/json' `
    -Body $listBody
$existingCollections = @(ConvertFrom-MilvusRestResponse -Response $response -Operation List)
$inventory = Resolve-MilvusResetInventory `
    -ExistingCollections $existingCollections `
    -ExpectedCollections $expectedCollections `
    -Mode $Mode

[pscustomobject]@{
    schemaVersion = 1
    mode = $Mode
    composeProject = 'chatagent'
    database = 'default'
    endpoint = $MilvusEndpoint
    expectedCollections = $expectedCollections
    presentTargets = $inventory.presentTargets
    allCollections = $inventory.allCollections
    applicationOwnedObjectPrefix = $null
    objectStorageAuthority = 'Milvus garbage collection'
    verifiedAt = (Get-Date).ToUniversalTime().ToString('o')
} | ConvertTo-Json -Depth 4
