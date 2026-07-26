$ErrorActionPreference = 'Stop'
$modulePath = Join-Path $PSScriptRoot 'MilvusResetTargetPolicy.psm1'
Import-Module -Name $modulePath -Force

$expected = @(
    'chat_file_parent_child_v2',
    'chat_knowledge_parent_child_v2',
    'chat_user_memory'
)

$emptyBefore = Resolve-MilvusResetInventory `
    -ExistingCollections @() -ExpectedCollections $expected -Mode Before
if ($emptyBefore.presentTargets.Count -ne 0 -or $emptyBefore.allCollections.Count -ne 0) {
    throw 'Before inventory should accept an empty Milvus instance.'
}
$emptyAfter = Resolve-MilvusResetInventory `
    -ExistingCollections @() -ExpectedCollections $expected -Mode After
if ($emptyAfter.presentTargets.Count -ne 0 -or $emptyAfter.allCollections.Count -ne 0) {
    throw 'After inventory should accept an empty Milvus instance.'
}

foreach ($invalidInventory in @($null, @(''), @('bad/name'))) {
    $rejected = $false
    try {
        Resolve-MilvusResetInventory `
            -ExistingCollections $invalidInventory -ExpectedCollections $expected -Mode Before |
            Out-Null
    } catch {
        $rejected = $true
    }
    if (-not $rejected) {
        throw 'Null, blank, or malformed collection inventory did not fail closed.'
    }
}

foreach ($endpoint in @(
    'http://localhost:19530',
    'http://127.0.0.1:19531',
    'http://127.0.0.1:19530/path',
    'http://user@127.0.0.1:19530',
    'http://192.0.2.10:19530'
)) {
    $endpointRejected = $false
    try {
        Assert-ExactLocalMilvusEndpoint -Endpoint $endpoint | Out-Null
    } catch {
        $endpointRejected = $true
    }
    if (-not $endpointRejected) {
        throw 'A non-authorized Milvus endpoint did not fail before HTTP.'
    }
}
Assert-ExactLocalMilvusEndpoint -Endpoint 'http://127.0.0.1:19530' | Out-Null

$emptyList = @(ConvertFrom-MilvusRestResponse `
    -Response ([pscustomobject]@{ code = 0; data = @() }) -Operation List)
if ($emptyList.Count -ne 0) {
    throw 'A code=0 empty list response was not accepted.'
}
$singleList = @(ConvertFrom-MilvusRestResponse `
    -Response ([pscustomobject]@{ code = 0; data = @('chat_user_memory') }) -Operation List)
$multipleList = @(ConvertFrom-MilvusRestResponse `
    -Response ([pscustomobject]@{ code = 0; data = @('chat_user_memory', 'shared_collection') }) -Operation List)
if ($singleList.Count -ne 1 -or $multipleList.Count -ne 2) {
    throw 'Valid single or multiple collection list shapes were not preserved.'
}
ConvertFrom-MilvusRestResponse `
    -Response ([pscustomobject]@{ code = 0 }) -Operation Drop | Out-Null
foreach ($badResponse in @(
    [pscustomobject]@{ data = @() },
    [pscustomobject]@{ code = 7; data = @() },
    [pscustomobject]@{ code = $false; data = @() },
    [pscustomobject]@{ code = [double]0.4; data = @() },
    [pscustomobject]@{ code = [char]0; data = @() },
    [pscustomobject]@{ code = [DayOfWeek]::Sunday; data = @() },
    [pscustomobject]@{ code = [double]::NaN; data = @() },
    [pscustomobject]@{ code = [double]::PositiveInfinity; data = @() },
    [pscustomobject]@{ code = 0; data = $null },
    [pscustomobject]@{ code = 0; data = 'not-an-array' }
)) {
    $responseRejected = $false
    try {
        ConvertFrom-MilvusRestResponse -Response $badResponse -Operation List | Out-Null
    } catch {
        $responseRejected = $true
    }
    if (-not $responseRejected) {
        throw 'Malformed or unsuccessful Milvus response did not fail closed.'
    }
}

$before = Resolve-MilvusResetInventory `
    -ExistingCollections @('shared_collection', 'chat_file_parent_child_v2') `
    -ExpectedCollections $expected `
    -Mode Before
if ($before.presentTargets -ne 'chat_file_parent_child_v2') {
    throw 'Before inventory did not preserve the exact target.'
}

$after = Resolve-MilvusResetInventory `
    -ExistingCollections @('shared_collection') `
    -ExpectedCollections $expected `
    -Mode After
if ($after.presentTargets.Count -ne 0) {
    throw 'After inventory should accept an absent target set.'
}

$unknownRejected = $false
try {
    Resolve-MilvusResetInventory `
        -ExistingCollections @('chat_unknown_collection') `
        -ExpectedCollections $expected `
        -Mode Before | Out-Null
} catch {
    $unknownRejected = $true
}
if (-not $unknownRejected) {
    throw 'Unknown chat_* collection did not fail closed.'
}

foreach ($caseVariant in @('CHAT_USER_MEMORY', 'Chat_User_Memory')) {
    foreach ($mode in @('Before', 'After')) {
        $caseVariantRejected = $false
        try {
            Resolve-MilvusResetInventory `
                -ExistingCollections @($caseVariant) `
                -ExpectedCollections $expected `
                -Mode $mode | Out-Null
        } catch {
            $caseVariantRejected = $true
        }
        if (-not $caseVariantRejected) {
            throw "Case-variant target was authorized during $mode validation."
        }
    }

    $caseVariantDrops = [System.Collections.Generic.List[string]]::new()
    $caseVariantDestructiveRejected = $false
    try {
        Invoke-MilvusAuthorizedReset `
            -ExpectedCollections $expected `
            -ListCollections { @($caseVariant) } `
            -DropCollection { param($collection) $caseVariantDrops.Add($collection) | Out-Null } |
            Out-Null
    } catch {
        $caseVariantDestructiveRejected = $true
    }
    if (-not $caseVariantDestructiveRejected -or $caseVariantDrops.Count -ne 0) {
        throw 'Case-variant target did not fail before every drop callback.'
    }
}

$remainingRejected = $false
try {
    Resolve-MilvusResetInventory `
        -ExistingCollections @('chat_user_memory') `
        -ExpectedCollections $expected `
        -Mode After | Out-Null
} catch {
    $remainingRejected = $true
}
if (-not $remainingRejected) {
    throw 'After verification accepted a remaining target.'
}

$drops = [System.Collections.Generic.List[string]]::new()
$reset = Invoke-MilvusAuthorizedReset `
    -ExpectedCollections $expected `
    -ListCollections { @('shared_collection', 'chat_file_parent_child_v2') } `
    -DropCollection { param($collection) $drops.Add($collection) | Out-Null }
if ($drops.Count -ne 1 -or $drops[0] -ne 'chat_file_parent_child_v2') {
    throw 'Authorized reset did not drop only the immutable exact target list.'
}
if ([string]::IsNullOrWhiteSpace($reset.inventoryHash)) {
    throw 'Authorized reset did not bind the destructive inventory to a hash.'
}

$sameInventoryHash = (Invoke-MilvusAuthorizedReset `
    -ExpectedCollections $expected `
    -ListCollections { @('chat_file_parent_child_v2', 'shared_collection') } `
    -DropCollection { param($collection) }).inventoryHash
$changedInventoryHash = (Invoke-MilvusAuthorizedReset `
    -ExpectedCollections $expected `
    -ListCollections { @('shared_collection', 'another_shared_collection') } `
    -DropCollection { param($collection) }).inventoryHash
if ($sameInventoryHash -cne $reset.inventoryHash) {
    throw 'Inventory hash changed when only collection ordering changed.'
}
if ($changedInventoryHash -ceq $reset.inventoryHash) {
    throw 'Inventory hash did not change when inventory content changed.'
}

foreach ($invalidCode in @(
    $false,
    [double]0.4,
    [char]0,
    [DayOfWeek]::Sunday,
    [double]::NaN,
    [double]::PositiveInfinity,
    1
)) {
    $invalidListDrops = [System.Collections.Generic.List[string]]::new()
    $invalidListRejected = $false
    try {
        Invoke-MilvusAuthorizedReset `
            -ExpectedCollections $expected `
            -ListCollections {
                ConvertFrom-MilvusRestResponse `
                    -Response ([pscustomobject]@{ code = $invalidCode; data = @('chat_user_memory') }) `
                    -Operation List
            } `
            -DropCollection { param($collection) $invalidListDrops.Add($collection) | Out-Null } |
            Out-Null
    } catch {
        $invalidListRejected = $true
    }
    if (-not $invalidListRejected -or $invalidListDrops.Count -ne 0) {
        throw 'Invalid List response code did not fail before every drop callback.'
    }
}

$unknownDrops = [System.Collections.Generic.List[string]]::new()
$unknownDestructiveRejected = $false
try {
    Invoke-MilvusAuthorizedReset `
        -ExpectedCollections $expected `
        -ListCollections { @('chat_file_parent_child_v2', 'chat_unknown_collection') } `
        -DropCollection { param($collection) $unknownDrops.Add($collection) | Out-Null } |
        Out-Null
} catch {
    $unknownDestructiveRejected = $true
}
if (-not $unknownDestructiveRejected -or $unknownDrops.Count -ne 0) {
    throw 'Unknown destructive-time inventory did not fail before every drop request.'
}

$sharedDrops = [System.Collections.Generic.List[string]]::new()
Invoke-MilvusAuthorizedReset `
    -ExpectedCollections $expected `
    -ListCollections { @('shared_collection') } `
    -DropCollection { param($collection) $sharedDrops.Add($collection) | Out-Null } |
    Out-Null
if ($sharedDrops.Count -ne 0) {
    throw 'Shared-only inventory produced a drop request.'
}

$emptyDrops = [System.Collections.Generic.List[string]]::new()
Invoke-MilvusAuthorizedReset `
    -ExpectedCollections $expected `
    -ListCollections { @() } `
    -DropCollection { param($collection) $emptyDrops.Add($collection) | Out-Null } |
    Out-Null
if ($emptyDrops.Count -ne 0) {
    throw 'Empty destructive inventory produced a drop request.'
}

$dropCalls = [System.Collections.Generic.List[string]]::new()
$dropFailed = $false
try {
    Invoke-MilvusAuthorizedReset `
        -ExpectedCollections $expected `
        -ListCollections { @('chat_file_parent_child_v2', 'chat_user_memory') } `
        -DropCollection {
            param($collection)
            $dropCalls.Add($collection) | Out-Null
            throw 'Milvus Drop request failed validation.'
        } | Out-Null
} catch {
    $dropFailed = $true
}
if (-not $dropFailed -or $dropCalls.Count -ne 1) {
    throw 'A failed first drop did not stop subsequent drop callbacks.'
}

$invalidDropCalls = [System.Collections.Generic.List[string]]::new()
$invalidDropRejected = $false
try {
    Invoke-MilvusAuthorizedReset `
        -ExpectedCollections $expected `
        -ListCollections { @('chat_file_parent_child_v2', 'chat_user_memory') } `
        -DropCollection {
            param($collection)
            $invalidDropCalls.Add($collection) | Out-Null
            ConvertFrom-MilvusRestResponse `
                -Response ([pscustomobject]@{ code = [double]0.4 }) `
                -Operation Drop | Out-Null
        } | Out-Null
} catch {
    $invalidDropRejected = $true
}
if (-not $invalidDropRejected -or $invalidDropCalls.Count -ne 1) {
    throw 'An invalid first Drop response did not stop subsequent drop callbacks.'
}

# A read-only preview is deliberately not accepted as authorization. The
# destructive orchestrator lists again; if the inventory changed to include an
# unknown application collection, no target may be dropped.
$preview = Resolve-MilvusResetInventory `
    -ExistingCollections @('chat_file_parent_child_v2') `
    -ExpectedCollections $expected `
    -Mode Before
$changedDrops = [System.Collections.Generic.List[string]]::new()
$changedInventoryRejected = $false
try {
    Invoke-MilvusAuthorizedReset `
        -ExpectedCollections $expected `
        -ListCollections { @($preview.presentTargets + 'chat_new_between_steps') } `
        -DropCollection { param($collection) $changedDrops.Add($collection) | Out-Null } |
        Out-Null
} catch {
    $changedInventoryRejected = $true
}
if (-not $changedInventoryRejected -or $changedDrops.Count -ne 0) {
    throw 'Inventory change between preview and destructive authorization was not fail-closed.'
}

Write-Output 'Milvus reset target policy contract passed.'
