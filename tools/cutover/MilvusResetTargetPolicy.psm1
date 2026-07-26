function Resolve-MilvusResetInventory {
    param(
        [Parameter(Mandatory = $true)]
        [AllowEmptyCollection()]
        [string[]]$ExistingCollections,
        [Parameter(Mandatory = $true)]
        [AllowEmptyCollection()]
        [string[]]$ExpectedCollections,
        [ValidateSet('Before', 'After')]
        [string]$Mode
    )

    if ($null -eq $ExistingCollections -or $null -eq $ExpectedCollections) {
        throw 'Milvus collection inventory must not be null.'
    }
    foreach ($collection in @($ExistingCollections) + @($ExpectedCollections)) {
        if ([string]::IsNullOrWhiteSpace($collection) -or
            $collection -notmatch '^[A-Za-z_][A-Za-z0-9_]*$') {
            throw 'Milvus collection inventory contains an invalid collection name.'
        }
    }

    $unknownChatAgentCollections = @(
        $ExistingCollections |
            Where-Object {
                $_ -like 'chat_*' -and $ExpectedCollections -cnotcontains $_
            }
    )
    if ($unknownChatAgentCollections.Count -gt 0) {
        throw "Unknown chat_* collection(s) require independent review: $($unknownChatAgentCollections -join ', ')"
    }

    $presentTargets = @(
        $ExpectedCollections |
            Where-Object { $ExistingCollections -ccontains $_ }
    )
    if ($Mode -eq 'After' -and $presentTargets.Count -gt 0) {
        throw "Milvus reset is incomplete; target collection(s) remain: $($presentTargets -join ', ')"
    }

    return [pscustomobject]@{
        presentTargets = $presentTargets
        allCollections = @($ExistingCollections)
    }
}

function Assert-ExactLocalMilvusEndpoint {
    param([Parameter(Mandatory = $true)][string]$Endpoint)

    if ($Endpoint -cne 'http://127.0.0.1:19530') {
        throw 'Milvus endpoint must be the exact authorized local endpoint.'
    }
    return $Endpoint
}

function ConvertFrom-MilvusRestResponse {
    param(
        [Parameter(Mandatory = $true)]$Response,
        [Parameter(Mandatory = $true)]
        [ValidateSet('List', 'Drop')]
        [string]$Operation
    )

    $integralTypes = @(
        [byte], [sbyte], [int16], [uint16], [int32], [uint32], [int64], [uint64]
    )
    $hasIntegralCode = $false
    if ($null -ne $Response -and $null -ne $Response.PSObject.Properties['code']) {
        foreach ($integralType in $integralTypes) {
            if ($Response.code -is $integralType) {
                $hasIntegralCode = $true
                break
            }
        }
    }
    if (-not $hasIntegralCode -or [decimal]$Response.code -ne [decimal]0) {
        throw "Milvus $Operation request failed validation."
    }
    if ($Operation -eq 'Drop') {
        return $true
    }
    if ($null -eq $Response.PSObject.Properties['data'] -or $null -eq $Response.data) {
        throw 'Milvus List response failed validation.'
    }
    if ($Response.data -is [string] -or $Response.data -isnot [System.Collections.IEnumerable]) {
        throw 'Milvus List response failed validation.'
    }
    $collections = @($Response.data)
    foreach ($collection in $collections) {
        if ($collection -isnot [string] -or [string]::IsNullOrWhiteSpace($collection) -or
            $collection -notmatch '^[A-Za-z_][A-Za-z0-9_]*$') {
            throw 'Milvus List response failed validation.'
        }
    }
    return $collections
}

function Invoke-MilvusAuthorizedReset {
    param(
        [Parameter(Mandatory = $true)]
        [string[]]$ExpectedCollections,
        [Parameter(Mandatory = $true)]
        [scriptblock]$ListCollections,
        [Parameter(Mandatory = $true)]
        [scriptblock]$DropCollection
    )

    # The destructive invocation owns its own immediate inventory. A previous
    # preview is never accepted as deletion authority.
    $destructiveInventory = @(& $ListCollections)
    $authorization = Resolve-MilvusResetInventory `
        -ExistingCollections $destructiveInventory `
        -ExpectedCollections $ExpectedCollections `
        -Mode Before
    $authorizedTargets = @($authorization.presentTargets)
    $sortedInventory = [string[]]@($authorization.allCollections)
    [Array]::Sort($sortedInventory, [StringComparer]::Ordinal)
    $canonicalInventory = $sortedInventory -join "`n"
    $inventoryBytes = [System.Text.Encoding]::UTF8.GetBytes($canonicalInventory)
    $sha256 = [System.Security.Cryptography.SHA256]::Create()
    try {
        $hashBytes = $sha256.ComputeHash($inventoryBytes)
    } finally {
        $sha256.Dispose()
    }
    $inventoryHash = -join @($hashBytes | ForEach-Object { $_.ToString('x2') })

    foreach ($collection in $authorizedTargets) {
        & $DropCollection $collection
    }

    return [pscustomobject]@{
        inventoryHash = $inventoryHash
        authorizedTargets = $authorizedTargets
        allCollections = @($authorization.allCollections)
    }
}

Export-ModuleMember -Function Resolve-MilvusResetInventory, Invoke-MilvusAuthorizedReset, Assert-ExactLocalMilvusEndpoint, ConvertFrom-MilvusRestResponse
