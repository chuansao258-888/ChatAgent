# BP-05 / BP-B02 offline broker-observation contract. It never contacts Docker, the
# broker, Redis or the backend: every rule is proven over supplied payloads and a
# fabricated HTTP status, plus the request object's own settings.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'baseline-monitor.ps1')

$pass = 0
$failures = [System.Collections.Generic.List[string]]::new()
$script:Sentinel = 'SENTINEL-BROKER-SECRET-DO-NOT-LOG'

function Assert-Throws([string]$Name, [scriptblock]$Body) {
    $threw = $false
    try { & $Body | Out-Null } catch { $threw = $true }
    if ($threw) { $script:pass++ } else { $script:failures.Add("expected abort: $Name") }
}

function Assert-ThrowsWith([string]$Name, [string]$ExpectedFragment, [scriptblock]$Body) {
    $threw = $false
    $message = ''
    try { & $Body | Out-Null } catch { $threw = $true; $message = [string]$_.Exception.Message }
    if (-not $threw) { $script:failures.Add("expected abort: $Name"); return }
    if ($message -notlike ('*' + $ExpectedFragment + '*')) {
        $script:failures.Add("$Name aborted with '$message', expected it to mention '$ExpectedFragment'")
        return
    }
    if ($message -like ('*' + $script:Sentinel + '*')) {
        $script:failures.Add("$Name leaked the broker credential into the failure message")
        return
    }
    $script:pass++
}

function Assert-True([string]$Name, [bool]$Condition) {
    if ($Condition) { $script:pass++ } else { $script:failures.Add("expected pass: $Name") }
}

function New-QueueRecord {
    param([string]$Name, [object]$Ready = 0, [object]$Unack = 0)
    $record = [ordered]@{ name = $Name; messages_ready = $Ready; messages_unacknowledged = $Unack }
    if ($null -eq $Ready) { $record.Remove('messages_ready') }
    if ($null -eq $Unack) { $record.Remove('messages_unacknowledged') }
    [pscustomobject]$record
}

function ConvertTo-QueueJson {
    param([object[]]$Records)
    if (@($Records).Count -eq 0) { return '[]' }
    ConvertTo-Json -InputObject @($Records) -Depth 4 -Compress
}

$fullPayload = ConvertTo-QueueJson @(
    (New-QueueRecord 'chat.agent.dispatch' 3 4),
    (New-QueueRecord 'retry.agent.10s' 5 6),
    (New-QueueRecord 'chat.dlq' 0 0),
    (New-QueueRecord 'knowledge.ingest.task' 7 8))

# The observation endpoint is a fixed loopback constant, never caller-supplied.
Assert-True 'broker endpoint is the pinned loopback management API' (
    $BaselineBrokerQueuesUri -eq 'http://127.0.0.1:15672/api/queues')
Assert-True 'expected agent queues cover main, delay and dead-letter' (
    $BaselineExpectedAgentQueues.Count -eq 3 -and
    $BaselineExpectedAgentQueues -contains 'chat.agent.dispatch' -and
    $BaselineExpectedAgentQueues -contains 'retry.agent.10s' -and
    $BaselineExpectedAgentQueues -contains 'chat.dlq')
Assert-True 'credentials are fixed guest plus the environment password variable' (
    $BaselineBrokerUser -eq 'guest' -and
    $BaselineBrokerPasswordVariable -eq 'CHATAGENT_RABBITMQ_PASSWORD')

# Request construction: read-only GET, no redirect following, no proxy, no ambient
# credentials, and the secret only inside the Basic header.
$request = New-BaselineBrokerRequest -Password $script:Sentinel
Assert-True 'request is a GET' ($request.Method -eq 'GET')
Assert-True 'request refuses to follow redirects' (-not $request.AllowAutoRedirect)
Assert-True 'request bypasses any system proxy' ($null -eq $request.Proxy)
Assert-True 'request sends no ambient credentials' (-not $request.UseDefaultCredentials)
Assert-True 'request is bounded' ($request.Timeout -eq $BaselineBrokerRequestTimeoutMs -and
    $request.ReadWriteTimeout -eq $BaselineBrokerRequestTimeoutMs)
Assert-True 'request targets the pinned loopback URI' ($request.RequestUri.AbsoluteUri -eq $BaselineBrokerQueuesUri)
$authHeader = $request.Headers.Get('Authorization')
$expectedToken = [System.Convert]::ToBase64String(
    [System.Text.Encoding]::UTF8.GetBytes('guest:' + $script:Sentinel))
Assert-True 'request carries Basic guest credentials' ($authHeader -eq ('Basic ' + $expectedToken))
Assert-True 'credential is not duplicated into a URL or user field' (
    -not $request.RequestUri.UserInfo -and [string]::IsNullOrEmpty($request.UserName) -and
    $request.RequestUri.Query -eq '')

# ---- payload validation: valid shapes ----
$totals = Resolve-BaselineQueueTotals -Json $fullPayload
Assert-True 'complete payload sums every queue' ($totals.ready -eq 15 -and $totals.unacknowledged -eq 18)
$zero = Resolve-BaselineQueueTotals -Json (ConvertTo-QueueJson @(
    (New-QueueRecord 'chat.agent.dispatch'), (New-QueueRecord 'retry.agent.10s'), (New-QueueRecord 'chat.dlq')))
Assert-True 'drained payload yields explicit zeros' ($zero.ready -eq 0 -and $zero.unacknowledged -eq 0)
$wrappedJson = '[' + (ConvertTo-QueueJson @(
    (New-QueueRecord 'chat.agent.dispatch' 1 1), (New-QueueRecord 'retry.agent.10s' 1 1),
    (New-QueueRecord 'chat.dlq' 1 1))) + ']'
$single = Resolve-BaselineQueueTotals -Json $wrappedJson
Assert-True 'single-array wrapper is flattened before validation' ($single.ready -eq 3 -and $single.unacknowledged -eq 3)
Assert-True 'totals are long-typed for resources.json' (
    $totals.ready -is [long] -and $totals.unacknowledged -is [long])

# ---- payload validation: fail closed ----
Assert-ThrowsWith 'missing payload aborts' 'empty payload' { Resolve-BaselineQueueTotals -Json $null }
Assert-ThrowsWith 'blank payload aborts' 'empty payload' { Resolve-BaselineQueueTotals -Json '   ' }
Assert-ThrowsWith 'malformed JSON aborts' 'malformed JSON' { Resolve-BaselineQueueTotals -Json '[{"name":' }
Assert-ThrowsWith 'empty queue list aborts' 'no queues' { Resolve-BaselineQueueTotals -Json '[]' }
Assert-ThrowsWith 'null queue record aborts' 'malformed (null) queue record' {
    Resolve-BaselineQueueTotals -Json ('[' + (ConvertTo-Json -InputObject @(
        (New-QueueRecord 'chat.agent.dispatch' 1 1), (New-QueueRecord 'retry.agent.10s' 1 1),
        (New-QueueRecord 'chat.dlq' 1 1), $null) -Depth 4 -Compress) + ']')
}
Assert-ThrowsWith 'queue record without a name aborts' 'without a name' {
    Resolve-BaselineQueueTotals -Json '[{"messages_ready":0,"messages_unacknowledged":0}]'
}
Assert-ThrowsWith 'blank queue name aborts' 'without a name' {
    Resolve-BaselineQueueTotals -Json '[{"name":" ","messages_ready":0,"messages_unacknowledged":0}]'
}
Assert-ThrowsWith 'duplicate queue records abort' 'duplicate records' {
    Resolve-BaselineQueueTotals -Json (ConvertTo-QueueJson @(
        (New-QueueRecord 'chat.agent.dispatch' 1 1), (New-QueueRecord 'chat.agent.dispatch' 2 2),
        (New-QueueRecord 'retry.agent.10s' 0 0), (New-QueueRecord 'chat.dlq' 0 0)))
}
foreach ($field in @('messages_ready', 'messages_unacknowledged')) {
    Assert-ThrowsWith "missing $field aborts" 'missing message counts' {
        $record = [ordered]@{ name = 'chat.agent.dispatch' }
        if ($field -eq 'messages_unacknowledged') { $record['messages_ready'] = 0 } else { $record['messages_unacknowledged'] = 0 }
        $json = ConvertTo-Json -InputObject @([pscustomobject]$record,
            (New-QueueRecord 'retry.agent.10s'), (New-QueueRecord 'chat.dlq')) -Depth 4 -Compress
        Resolve-BaselineQueueTotals -Json $json
    }
    foreach ($bad in @('oops', $true, $false)) {
        Assert-ThrowsWith "$field value '$bad' is not numeric" 'is not numeric' {
            $record = if ($field -eq 'messages_ready') {
                New-QueueRecord 'chat.agent.dispatch' $bad 0
            } else {
                New-QueueRecord 'chat.agent.dispatch' 0 $bad
            }
            Resolve-BaselineQueueTotals -Json (ConvertTo-QueueJson @(
                $record, (New-QueueRecord 'retry.agent.10s'), (New-QueueRecord 'chat.dlq')))
        }
    }
    foreach ($bad in @(-1, 1.5)) {
        Assert-ThrowsWith "$field value '$bad' is out of range" 'integral value >= 0' {
            $record = if ($field -eq 'messages_ready') {
                New-QueueRecord 'chat.agent.dispatch' $bad 0
            } else {
                New-QueueRecord 'chat.agent.dispatch' 0 $bad
            }
            Resolve-BaselineQueueTotals -Json (ConvertTo-QueueJson @(
                $record, (New-QueueRecord 'retry.agent.10s'), (New-QueueRecord 'chat.dlq')))
        }
    }
}
Assert-ThrowsWith 'null counter aborts' 'not numeric' {
    Resolve-BaselineQueueTotals -Json ('[' + (ConvertTo-Json -InputObject @(
        (New-QueueRecord 'chat.agent.dispatch' 0 0),
        [pscustomobject]@{ name = 'retry.agent.10s'; messages_ready = $null; messages_unacknowledged = 0 },
        (New-QueueRecord 'chat.dlq' 0 0)) -Depth 4 -Compress) + ']')
}
# Incomplete data: the agent queues must be observable, not assumed empty.
Assert-ThrowsWith 'payload without the dispatch queue aborts' 'chat.agent.dispatch' {
    Resolve-BaselineQueueTotals -Json (ConvertTo-QueueJson @(
        (New-QueueRecord 'retry.agent.10s'), (New-QueueRecord 'chat.dlq')))
}
Assert-ThrowsWith 'payload without the retry queue aborts' 'retry.agent.10s' {
    Resolve-BaselineQueueTotals -Json (ConvertTo-QueueJson @(
        (New-QueueRecord 'chat.agent.dispatch'), (New-QueueRecord 'chat.dlq')))
}
Assert-ThrowsWith 'payload without the dead-letter queue aborts' 'chat.dlq' {
    Resolve-BaselineQueueTotals -Json (ConvertTo-QueueJson @(
        (New-QueueRecord 'chat.agent.dispatch'), (New-QueueRecord 'retry.agent.10s')))
}
Assert-ThrowsWith 'unrelated queues cannot substitute for the agent path' 'missing expected agent queues' {
    Resolve-BaselineQueueTotals -Json (ConvertTo-QueueJson @(
        (New-QueueRecord 'knowledge.ingest.task' 4 4), (New-QueueRecord 'retry.ingest.30s' 9 9)))
}
# Validation precedes summation: a bad trailing record must abort, never sum a prefix.
Assert-ThrowsWith 'malformed last record aborts instead of summing the rest' 'missing message counts' {
    Resolve-BaselineQueueTotals -Json ('[' + (ConvertTo-Json -InputObject @(
        (New-QueueRecord 'chat.agent.dispatch' 3 3), (New-QueueRecord 'retry.agent.10s' 3 3),
        [pscustomobject]@{ name = 'chat.dlq'; messages_ready = 1 }) -Depth 4 -Compress) + ']')
}
Assert-ThrowsWith 'missing expected queue with valid counts elsewhere aborts instead of summing' 'missing expected agent queues' {
    Resolve-BaselineQueueTotals -Json (ConvertTo-QueueJson @(
        (New-QueueRecord 'chat.agent.dispatch' 99 99), (New-QueueRecord 'knowledge.ingest.task' 5 5)))
}

# ---- transport status handling (fabricated, no socket) ----
function Invoke-BaselineBrokerRequest {
    param([System.Net.HttpWebRequest]$Request)
    return $script:FakeObservation
}
function Get-ChatAgentLoadContainerId { param([string]$Key) if ($Key -ne 'RabbitMq') { throw 'wrong key' }; 'stub' }

function Set-FakeObservation([int]$StatusCode, [string]$Body) {
    $script:FakeObservation = [pscustomobject]@{ statusCode = $StatusCode; body = $Body }
}
$previousPassword = [Environment]::GetEnvironmentVariable('CHATAGENT_RABBITMQ_PASSWORD')
[Environment]::SetEnvironmentVariable('CHATAGENT_RABBITMQ_PASSWORD', $script:Sentinel, 'Process')
try {
    Set-FakeObservation 200 $fullPayload
    $viaRead = Get-BaselineQueueTotals
    Assert-True '200 payload reaches the validator' ($viaRead.ready -eq 15 -and $viaRead.unacknowledged -eq 18)

    foreach ($badStatus in @(301, 302, 307, 308)) {
        Set-FakeObservation $badStatus $fullPayload
        Assert-ThrowsWith "HTTP $badStatus aborts instead of following" 'redirected the queue observation' { Get-BaselineQueueTotals }
    }
    foreach ($denyStatus in @(401, 403)) {
        Set-FakeObservation $denyStatus '{}'
        Assert-ThrowsWith "HTTP $denyStatus aborts as a credential rejection" 'rejected the queue observation credentials' { Get-BaselineQueueTotals }
    }
    foreach ($serverStatus in @(404, 500, 503)) {
        Set-FakeObservation $serverStatus '[]'
        Assert-ThrowsWith "HTTP $serverStatus aborts" 'queue observation failed' { Get-BaselineQueueTotals }
    }
    Set-FakeObservation 200 ''
    Assert-ThrowsWith '200 with an empty body aborts' 'empty queue payload' { Get-BaselineQueueTotals }
    Set-FakeObservation 200 '   '
    Assert-ThrowsWith '200 with a blank body aborts' 'empty queue payload' { Get-BaselineQueueTotals }
    Set-FakeObservation 200 'not json at all'
    Assert-ThrowsWith '200 with a non-JSON body aborts' 'malformed JSON' { Get-BaselineQueueTotals }
    Set-FakeObservation 200 '[]'
    Assert-ThrowsWith '200 with an empty queue array aborts' 'no queues' { Get-BaselineQueueTotals }
    Set-FakeObservation 0 ''
    Assert-ThrowsWith 'unreachable broker (no status) aborts' 'queue observation failed' { Get-BaselineQueueTotals }

    # No failure path may surface the credential.
    [Environment]::SetEnvironmentVariable('CHATAGENT_RABBITMQ_PASSWORD', ' ', 'Process')
    Assert-ThrowsWith 'blank password aborts without echoing a value' 'CHATAGENT_RABBITMQ_PASSWORD' {
        Read-BaselineBrokerQueuesJson
    }
} finally {
    [Environment]::SetEnvironmentVariable('CHATAGENT_RABBITMQ_PASSWORD', $previousPassword, 'Process')
}

# The isolated-stack gate must abort before any request is attempted.
function Get-ChatAgentLoadContainerId { param([string]$Key) throw 'The load-test stack has not been initialized; call Initialize-ChatAgentLoadStack first.' }
Assert-ThrowsWith 'uninitialized isolated stack aborts the read' 'load-test stack has not been initialized' {
    Read-BaselineBrokerQueuesJson
}

# ---- sample schema stays numeric ----
$sample = [pscustomobject]@{
    timestampMs = 1L; backendCpuMs = 2L; logicalProcessors = 8L; backendWorkingSetBytes = 4L
    availableMemoryBytes = 5L; ready = $totals.ready; unacknowledged = $totals.unacknowledged
    permits = 0L; pendingOutbox = 0L
}
$verified = $true
foreach ($property in $sample.PSObject.Properties) {
    try { $null = Assert-BaselineIntegralValue -Value $property.Value -Label "field $($property.Name)" }
    catch { $verified = $false }
}
Assert-True 'a well-formed sample passes the numeric schema gate' $verified
foreach ($badField in @('ready', 'backendCpuMs', 'permits', 'pendingOutbox')) {
    Assert-ThrowsWith "sample field $badField as text aborts" 'not numeric' {
        $broken = @{}
        foreach ($property in $sample.PSObject.Properties) { $broken[$property.Name] = $property.Value }
        $broken[$badField] = 'unknown'
        foreach ($property in $sample.PSObject.Properties) {
            $null = Assert-BaselineIntegralValue -Value $broken[$property.Name] -Label "sample field $($property.Name)"
        }
    }
    Assert-ThrowsWith "sample field $badField as null aborts" 'not numeric' {
        $broken = @{}
        foreach ($property in $sample.PSObject.Properties) { $broken[$property.Name] = $property.Value }
        $broken[$badField] = $null
        foreach ($property in $sample.PSObject.Properties) {
            $null = Assert-BaselineIntegralValue -Value $broken[$property.Name] -Label "sample field $($property.Name)"
        }
    }
}
Assert-ThrowsWith 'fractional cpu aborts the integral schema' 'integral value' {
    $null = Assert-BaselineIntegralValue -Value 1234.567 -Label 'backendCpuMs'
}
Assert-ThrowsWith 'negative counter aborts the schema' 'integral value >= 0' {
    $null = Assert-BaselineIntegralValue -Value (-1) -Label 'ready'
}

foreach ($failure in $failures) { Write-Output ('FAIL ' + $failure) }
Write-Output ('BP-B02 broker observation checks passed: ' + $pass + ', failed: ' + $failures.Count)
if ($failures.Count -gt 0) { throw 'BP-B02 broker observation checks failed.' }
