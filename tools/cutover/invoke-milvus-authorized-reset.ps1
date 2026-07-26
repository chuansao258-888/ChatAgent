param(
    [string]$MilvusEndpoint = 'http://127.0.0.1:19530'
)

$ErrorActionPreference = 'Stop'
$policyModule = Join-Path $PSScriptRoot 'MilvusResetTargetPolicy.psm1'
$expectedCollections = @(
    'chat_file_parent_child_v2',
    'chat_knowledge_parent_child_v2',
    'chat_user_memory'
)
Import-Module -Name $policyModule -Force
Assert-ExactLocalMilvusEndpoint -Endpoint $MilvusEndpoint | Out-Null

$listCollections = {
    $body = @{ dbName = 'default' } | ConvertTo-Json -Compress
    $response = Invoke-RestMethod -Method Post `
        -Uri "$MilvusEndpoint/v2/vectordb/collections/list" `
        -ContentType 'application/json' `
        -Body $body
    @(ConvertFrom-MilvusRestResponse -Response $response -Operation List)
}
$dropCollection = {
    param([string]$Collection)
    $body = @{
        dbName = 'default'
        collectionName = $Collection
    } | ConvertTo-Json -Compress
    $response = Invoke-RestMethod -Method Post `
        -Uri "$MilvusEndpoint/v2/vectordb/collections/drop" `
        -ContentType 'application/json' `
        -Body $body
    ConvertFrom-MilvusRestResponse -Response $response -Operation Drop | Out-Null
}

$result = Invoke-MilvusAuthorizedReset `
    -ExpectedCollections $expectedCollections `
    -ListCollections $listCollections `
    -DropCollection $dropCollection

[pscustomobject]@{
    schemaVersion = 1
    endpoint = $MilvusEndpoint
    database = 'default'
    inventoryHash = $result.inventoryHash
    authorizedTargets = $result.authorizedTargets
    allCollections = $result.allCollections
    completedAt = (Get-Date).ToUniversalTime().ToString('o')
} | ConvertTo-Json -Depth 4
