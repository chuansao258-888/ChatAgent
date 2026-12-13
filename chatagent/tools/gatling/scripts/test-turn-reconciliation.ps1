# BP-04 offline tests. Replace only the psql boundary, never inspect a real stack.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'turn-reconciliation.ps1')
$dir = Join-Path ([IO.Path]::GetTempPath()) ('bp04-' + [guid]::NewGuid().ToString('N'))
$prefix = 'capacity-012345abcdef'
$ledger = Join-Path $dir 'turn-ledger.jsonl'
$clock = Join-Path $dir 'injection.json'
$script:samples = @()
$script:queries = 0
$script:checks = 0
$script:sql = $null
function Get-TurnDatabaseEvidence([string]$Sql) {
    if (!$Sql.Contains('COPY') -or !$Sql.Contains($prefix)) { throw 'Missing batch keys' }
    $script:queries++
    $script:sql = $Sql
    $script:samples
}
function Assert-Rejected([string]$Name) {
    try { Invoke-TurnReconciliation -RunDir $dir -Prefix $prefix | Out-Null }
    catch {
        if ($_.Exception.Message.Contains($prefix)) { throw 'Leaked generated identifier' }
        $script:checks++
        return
    }
    throw "Expected rejection for $Name"
}
function Write-Fixture {
    $turn | ConvertTo-Json -Compress | Set-Content $ledger -Encoding Ascii
    $script:samples = @($db | ConvertTo-Json -Compress)
}
function Write-Clock([string]$RunId, [int]$Entered, [int]$Submitted, [int]$SetupFailed) {
    Set-Content $clock ('{"runId":"' + $RunId + '","schemaVersion":1,"workloadVersion":"single-turn-closed-v4",' +
        '"entered":' + $Entered + ',"submitted":' + $Submitted + ',"setupFailed":' + $SetupFailed + '}') -Encoding Ascii
}
function Reset-Turn {
    $turn.runId=$prefix; $turn.schemaVersion=1; $turn.workloadVersion='single-turn-closed-v4'
    $turn.outcome='successful'; $turn.http='OK'; $turn.sse='SUCCESS'; $turn.hasContent=$true
    $turn.httpMs=40; $turn.firstTextMs=10; $turn.doneMs=20
}
function Reset-Database {
    $db.users=1; $db.assistants=1; $db.completed=2; $db.messages=2; $db.nonblank=1
    $db.metrics=1; $db.status='SUCCESS'; $db.sameUser=$true; $db.outboxes=1; $db.sent=1
    $db.sessionId=$turn.sessionId; $db.turnId=$turn.turnId; $db.username=$turn.username
}
New-Item -ItemType Directory -Path $dir | Out-Null
try {
    $turn = [ordered]@{
        runId=$prefix; schemaVersion=1; workloadVersion='single-turn-closed-v4'
        username="$prefix-01234567-abc"; sessionId='12345'; turnId=[guid]::NewGuid().ToString()
        submittedMs=1700000000000; httpMs=40; firstTextMs=10; doneMs=20
        outcome='successful'; http='OK'; sse='SUCCESS'; hasContent=$true
    }
    $db = [ordered]@{
        sessionId=$turn.sessionId; turnId=$turn.turnId; username=$turn.username
        users=1; assistants=1; completed=2; messages=2; nonblank=1
        metrics=1; status='SUCCESS'; sameUser=$true; outboxes=1; sent=1
    }
    Write-Clock $prefix 1 1 0
    Write-Fixture
    $result = Invoke-TurnReconciliation -RunDir $dir -Prefix $prefix
    if ($result.successful -ne 1 -or $result.submitted -ne 1 -or $script:queries -ne 1) { throw 'Expected one audited success' }
    $script:checks++
    foreach ($field in 'users','assistants','messages','metrics','outboxes','sent','completed','nonblank') {
        $saved = $db[$field]
        foreach ($bad in 0,3) {
            $db[$field] = $bad
            Write-Fixture
            Assert-Rejected $field
        }
        $db[$field] = $saved
    }
    foreach ($bad in 'PARTIAL','BLOCKED','ERROR') {
        $db.status = $bad
        Write-Fixture
        Assert-Rejected $bad
    }
    $db.status = 'SUCCESS'
    $db.sameUser = $false
    Write-Fixture
    Assert-Rejected 'wrong metric owner'
    $db.sameUser = $true
    Write-Fixture
    $script:samples = @()
    Assert-Rejected 'no database rows'
    Write-Fixture
    $script:samples += $script:samples
    Assert-Rejected 'duplicate evidence'
    Write-Fixture
    $db.turnId = [guid]::NewGuid().ToString()
    $script:samples += ($db | ConvertTo-Json -Compress)
    Assert-Rejected 'extra database key'
    $script:samples = @($db | ConvertTo-Json -Compress)
    Assert-Rejected 'wrong key with equal totals'
    $db.turnId = $turn.turnId
    foreach ($field in 'http','sse','outcome','hasContent','firstTextMs','username','sessionId','turnId','runId','schemaVersion','workloadVersion') {
        $saved = $turn[$field]
        $turn[$field] = 'invalid'
        Write-Fixture
        Assert-Rejected $field
        $turn[$field] = $saved
    }
    Write-Fixture
    Write-Clock $prefix 2 1 1
    Assert-Rejected 'setup failure'
    Write-Clock $prefix 2 2 0
    Assert-Rejected 'missing ledger row'
    $turn | ConvertTo-Json -Compress | Add-Content $ledger -Encoding Ascii
    Assert-Rejected 'duplicate ledger row'
    Set-Content $ledger ($turn | ConvertTo-Json -Compress) -Encoding Ascii
    Write-Clock 'capacity-ffee00112233' 1 1 0
    Assert-Rejected 'foreign injection runId'
    Write-Clock $prefix 1 1 0
    $turn.runId = 'capacity-ffee00112233'
    Write-Fixture
    Assert-Rejected 'foreign ledger runId'
    $turn.runId = $prefix
    Write-Fixture
    # A stream timeout with a late durable success stays a timeout.
    $turn.outcome = 'timedOut'
    $turn.sse = 'TIMEOUT'
    $turn.doneMs = $null
    Write-Fixture
    $result = Invoke-TurnReconciliation -RunDir $dir -Prefix $prefix
    if ($result.timedOut -ne 1 -or $result.successful -ne 0 -or $result.submitted -ne 1) { throw 'Late success promoted timeout' }
    $script:checks++
    # The client deadline can expire with no matched frame at all; full durable evidence keeps it a timeout.
    Reset-Turn
    Reset-Database
    $turn.outcome='timedOut'; $turn.http='ERROR'; $turn.sse='NOT_OBSERVED'; $turn.hasContent=$false
    $turn.httpMs=30017; $turn.firstTextMs=$null; $turn.doneMs=$null
    Write-Fixture
    $result = Invoke-TurnReconciliation -RunDir $dir -Prefix $prefix
    if ($result.timedOut -ne 1 -or $result.successful -ne 0 -or $result.submitted -ne 1) { throw 'Unobserved deadline miscounted' }
    $script:checks++
    foreach ($field in 'outboxes','sent','metrics') {
        $saved = $db[$field]
        $db[$field] = 0
        Write-Fixture
        Assert-Rejected 'unobserved timeout without durable evidence'
        $db[$field] = $saved
    }
    Reset-Database
    $script:samples = @()
    Assert-Rejected 'unobserved timeout without any database row'
    Write-Fixture
    # A request error before the deadline is a terminal failure, never a timeout.
    $turn.httpMs = 1200
    Write-Fixture
    Assert-Rejected 'early request error labelled timeout'
    $turn.outcome = 'terminalFailed'
    $db.status = 'ERROR'
    Write-Fixture
    $result = Invoke-TurnReconciliation -RunDir $dir -Prefix $prefix
    if ($result.terminalFailed -ne 1 -or $result.timedOut -ne 0 -or $result.submitted -ne 1) { throw 'Request error not terminal failure' }
    $script:checks++
    $turn.httpMs = 30017
    Write-Fixture
    Assert-Rejected 'deadline error labelled terminal failure'
    # BP-D11 DONE_WITHOUT_CONTENT: measurable deliveryFailed subset with full durable SUCCESS.
    Reset-Turn
    Reset-Database
    $turn.outcome='terminalFailed'; $turn.http='OK'; $turn.sse='DONE_WITHOUT_CONTENT'; $turn.hasContent=$false
    $turn.firstTextMs=$null; $turn.doneMs=$null
    Write-Fixture
    $script:samples = @($db | ConvertTo-Json -Compress)
    $result = Invoke-TurnReconciliation -RunDir $dir -Prefix $prefix
    if ($result.terminalFailed -ne 1 -or $result.deliveryFailed -ne 1 -or $result.durableSuccessful -ne 1 -or
        $result.successful -ne 0 -or $result.submitted -ne 1) { throw 'Delivery failure miscounted' }
    $script:checks++
    foreach ($mutation in 'hasContent','firstTextMs','doneMs','http','sse','users','consumerStatus') {
        Reset-Turn
        $turn.outcome='terminalFailed'; $turn.http='OK'; $turn.sse='DONE_WITHOUT_CONTENT'; $turn.hasContent=$false
        $turn.firstTextMs=$null; $turn.doneMs=$null
        Reset-Database
        switch ($mutation) {
            'hasContent'     { $turn.hasContent = $true }
            'firstTextMs'    { $turn.firstTextMs = 10 }
            'doneMs'         { $turn.doneMs = 1200 }
            'http'           { $turn.http = 'ERROR' }
            'sse'            { $turn.sse = 'AI_ERROR' }
            'users'          { $db.users = 0 }
            'consumerStatus' { $db.status = 'ERROR' }
        }
        Write-Fixture
        $script:samples = @($db | ConvertTo-Json -Compress)
        Assert-Rejected "delivery failure mutation $mutation"
    }
    # NOT_OBSERVED is not the delivery token: it stays an ordinary terminal failure with zero extra counts.
    Reset-Turn
    $turn.outcome='terminalFailed'; $turn.http='OK'; $turn.sse='NOT_OBSERVED'; $turn.hasContent=$false
    $turn.firstTextMs=$null; $turn.doneMs=$null
    Reset-Database
    $db.status = 'ERROR'
    Write-Fixture
    $script:samples = @($db | ConvertTo-Json -Compress)
    $result = Invoke-TurnReconciliation -RunDir $dir -Prefix $prefix
    if ($result.terminalFailed -ne 1 -or $result.deliveryFailed -ne 0 -or $result.durableSuccessful -ne 0 -or
        $result.successful -ne 0) { throw 'Non-SUCCESS failure gained delivery counts' }
    $script:checks++
    # Nothing observed cannot carry stream evidence.
    Reset-Turn
    Reset-Database
    $turn.outcome='timedOut'; $turn.http='ERROR'; $turn.sse='NOT_OBSERVED'; $turn.httpMs=30017
    $turn.hasContent=$true; $turn.firstTextMs=120; $turn.doneMs=$null
    Write-Fixture
    Assert-Rejected 'unobserved timeout with stream content'
    Reset-Turn
    Reset-Database
    $turn.outcome='timedOut'; $turn.http='ERROR'; $turn.sse='NOT_OBSERVED'; $turn.hasContent=$false
    $turn.httpMs=30017; $turn.firstTextMs=$null; $turn.doneMs=30017
    Write-Fixture
    Assert-Rejected 'unobserved timeout with completion'
    # Multi-row COPY must reach PostgreSQL as LF-terminated data, never CRLF.
    Reset-Turn
    Reset-Database
    $other = [pscustomobject][ordered]@{
        runId=$prefix; schemaVersion=1; workloadVersion='single-turn-closed-v4'
        username="$prefix-89abcdef-002"; sessionId='54321'; turnId=[guid]::NewGuid().ToString()
        submittedMs=1700000000000; httpMs=40; firstTextMs=10; doneMs=20
        outcome='successful'; http='OK'; sse='SUCCESS'; hasContent=$true
    }
    $second = [pscustomobject][ordered]@{
        sessionId=$other.sessionId; turnId=$other.turnId; username=$other.username
        users=1; assistants=1; completed=2; messages=2; nonblank=1
        metrics=1; status='SUCCESS'; sameUser=$true; outboxes=1; sent=1
    }
    @(($turn | ConvertTo-Json -Compress), ($other | ConvertTo-Json -Compress)) | Set-Content $ledger -Encoding Ascii
    Write-Clock $prefix 2 2 0
    $script:samples = @(($db | ConvertTo-Json -Compress), ($second | ConvertTo-Json -Compress))
    $result = Invoke-TurnReconciliation -RunDir $dir -Prefix $prefix
    if ($result.submitted -ne 2 -or $result.successful -ne 2 -or $result.durableSuccessful -ne 2 -or
        $result.deliveryFailed -ne 0) { throw 'Two-row COPY not reconciled' }
    if ($script:sql.Contains("`r")) { throw 'COPY statement still contains CR' }
    if (@($script:sql -split "`n" | Where-Object { $_ -match "$prefix-89abcdef-002`$" }).Count -ne 1) { throw 'Second COPY row lost' }
    $script:checks++
    # BP-D11 true mixed outcomes: one normal success and one delivery failure with full durable SUCCESS.
    $delivery = [pscustomobject][ordered]@{
        runId=$prefix; schemaVersion=1; workloadVersion='single-turn-closed-v4'
        username="$prefix-fedcba98-003"; sessionId='99999'; turnId=[guid]::NewGuid().ToString()
        submittedMs=1700000000000; httpMs=1200; firstTextMs=$null; doneMs=$null
        outcome='terminalFailed'; http='OK'; sse='DONE_WITHOUT_CONTENT'; hasContent=$false
    }
    $deliveryDb = [pscustomobject][ordered]@{
        sessionId=$delivery.sessionId; turnId=$delivery.turnId; username=$delivery.username
        users=1; assistants=1; completed=2; messages=2; nonblank=1
        metrics=1; status='SUCCESS'; sameUser=$true; outboxes=1; sent=1
    }
    Reset-Turn
    Reset-Database
    @(($turn | ConvertTo-Json -Compress), ($delivery | ConvertTo-Json -Compress)) | Set-Content $ledger -Encoding Ascii
    Write-Clock $prefix 2 2 0
    $script:samples = @(($db | ConvertTo-Json -Compress), ($deliveryDb | ConvertTo-Json -Compress))
    $result = Invoke-TurnReconciliation -RunDir $dir -Prefix $prefix
    if ($result.submitted -ne 2 -or $result.successful -ne 1 -or $result.terminalFailed -ne 1 -or $result.timedOut -ne 0 -or
        $result.durableSuccessful -ne 2 -or $result.deliveryFailed -ne 1) { throw 'Mixed-outcome reconciliation miscounted' }
    $script:checks++
    "BP-04 reconciliation checks passed: $script:checks"
} finally {
    Remove-Item -LiteralPath $ledger,$clock -Force -ErrorAction SilentlyContinue
    Remove-Item -LiteralPath $dir -Force
}
