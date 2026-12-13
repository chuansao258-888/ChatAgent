# BP-05 baseline resource sampling (P1-B).
# Dot-sourced only; this file starts no loop and owns no sampling schedule.
# The caller samples once per second against the isolated chatagent-loadtest stack
# (see PK-015/PK-019/PK-021); missing or slow observations throw so they can never
# be recorded as zero.

. (Join-Path $PSScriptRoot 'limiter-run-support.ps1')

# BP-B02: backlog counters come from the broker management API, never from
# `docker exec ... rabbitmqctl list_queues`. That CLI path joins the Erlang
# distribution on every call and measured 1661 ms against the live isolated
# container (review measured 1925 ms), so it cannot sustain a one-per-second
# sample and would make the sampler itself a load source. The loopback API returns
# the same fields in ~5 ms.
$BaselineBrokerQueuesUri = 'http://127.0.0.1:15672/api/queues'
$BaselineBrokerRequestTimeoutMs = 2000
$BaselineBrokerUser = 'guest'
$BaselineBrokerPasswordVariable = 'CHATAGENT_RABBITMQ_PASSWORD'
# The agent path AC-05 measures. A payload without all of them is incomplete
# evidence, not a drained broker.
$BaselineExpectedAgentQueues = @('chat.agent.dispatch', 'retry.agent.10s', 'chat.dlq')

function Assert-BaselineIntegralValue {
    param([object]$Value, [string]$Label)
    if ($null -eq $Value -or $Value -is [bool] -or $Value -is [string]) {
        throw "$Label is not numeric."
    }
    if ($Value -isnot [int] -and $Value -isnot [long] -and
        $Value -isnot [double] -and $Value -isnot [decimal]) {
        throw "$Label is not numeric."
    }
    if ($Value -is [double] -and
        ([double]::IsNaN([double]$Value) -or [double]::IsInfinity([double]$Value))) {
        throw "$Label is not finite."
    }
    if ([double]$Value -ne [math]::Floor([double]$Value) -or [double]$Value -lt 0) {
        throw "$Label must be an integral value >= 0."
    }
    [long]$Value
}

function Resolve-BaselineQueueTotals {
    # Pure validator over one management API payload. Nothing is summed until every
    # record has passed, so a malformed record can neither be dropped silently nor
    # contribute to a partial backlog.
    param([string]$Json)
    $text = [string]$Json
    if ([string]::IsNullOrWhiteSpace($text)) {
        throw 'Broker queue observation returned an empty payload.'
    }
    $parsed = $null
    try { $parsed = $text | ConvertFrom-Json }
    catch { throw 'Broker queue observation returned malformed JSON.' }
    $queues = @(Get-BaselineQueueRows -Parsed $parsed)
    if ($null -eq $parsed -or $queues.Count -eq 0) {
        throw 'Broker queue observation returned no queues; the expected agent queues are missing.'
    }

    $validated = @()
    $seenNames = @{}
    foreach ($queue in $queues) {
        if ($null -eq $queue) {
            throw 'Broker queue observation returned a malformed (null) queue record.'
        }
        $nameProperty = $queue.PSObject.Properties['name']
        if ($null -eq $nameProperty -or [string]::IsNullOrWhiteSpace([string]$queue.name)) {
            throw 'Broker queue observation returned a queue record without a name.'
        }
        $name = [string]$queue.name
        if ($seenNames.ContainsKey($name)) {
            throw "Broker queue observation returned duplicate records for queue '$name'."
        }
        $seenNames[$name] = $true
        $readyProperty = $queue.PSObject.Properties['messages_ready']
        $unacknowledgedProperty = $queue.PSObject.Properties['messages_unacknowledged']
        if ($null -eq $readyProperty -or $null -eq $unacknowledgedProperty) {
            throw "Broker queue observation for '$name' is missing message counts."
        }
        $validated += [pscustomobject]@{
            name = $name
            ready = Assert-BaselineIntegralValue -Value $queue.messages_ready `
                -Label "Broker queue '$name' field messages_ready"
            unacknowledged = Assert-BaselineIntegralValue -Value $queue.messages_unacknowledged `
                -Label "Broker queue '$name' field messages_unacknowledged"
        }
    }

    $missing = @($BaselineExpectedAgentQueues | Where-Object { -not $seenNames.ContainsKey($_) })
    if ($missing.Count -gt 0) {
        throw ('Broker queue observation is missing expected agent queues: ' + ($missing -join ', '))
    }

    $ready = 0L
    $unacknowledged = 0L
    foreach ($queue in $validated) {
        $ready += [long]$queue.ready
        $unacknowledged += [long]$queue.unacknowledged
    }
    [pscustomobject]@{
        ready = $ready
        unacknowledged = $unacknowledged
    }
}

function Get-BaselineQueueRows {
    # ConvertFrom-Json can hand back one nested array (single-element pipeline or a
    # producer that wrapped the document); flatten before validating.
    param([object]$Parsed)
    $rows = @($Parsed)
    while ($rows.Count -eq 1 -and $rows[0] -is [System.Collections.IEnumerable] -and
           $rows[0] -isnot [psobject] -and $rows[0] -isnot [System.Collections.IDictionary]) {
        $rows = @($rows[0])
    }
    return $rows
}

function New-BaselineBrokerRequest {
    param([string]$Password)
    $request = [System.Net.WebRequest]::Create($BaselineBrokerQueuesUri)
    $request.Method = 'GET'
    $request.Timeout = $BaselineBrokerRequestTimeoutMs
    $request.ReadWriteTimeout = $BaselineBrokerRequestTimeoutMs
    # A redirect could hand the broker credential to another endpoint and a system
    # proxy could take the request off the machine, so both are refused outright.
    $request.AllowAutoRedirect = $false
    $request.Proxy = $null
    $request.UseDefaultCredentials = $false
    $token = [System.Convert]::ToBase64String(
        [System.Text.Encoding]::UTF8.GetBytes($BaselineBrokerUser + ':' + $Password))
    $request.Headers.Add('Authorization', ('Basic ' + $token))
    [System.Net.HttpWebRequest]$request
}

function Get-BaselineBrokerFailedObservation {
    # Non-2xx replies arrive as a WebException, so the status has to be read off the
    # wrapped response instead of a returned object. No response means unreachable.
    param([System.Management.Automation.ErrorRecord]$ErrorRecord)
    $webException = $ErrorRecord.Exception
    while ($null -ne $webException -and $webException -isnot [System.Net.WebException]) {
        $webException = $webException.InnerException
    }
    if ($null -eq $webException) { throw $ErrorRecord }
    $statusCode = 0
    if ($null -ne $webException.Response) {
        $statusCode = [int]$webException.Response.StatusCode
        $webException.Response.Close()
    }
    [pscustomobject]@{ statusCode = $statusCode; body = '' }
}

function Invoke-BaselineBrokerRequest {
    param([System.Net.HttpWebRequest]$Request)
    $response = $null
    try {
        $response = $Request.GetResponse()
    } catch {
        return Get-BaselineBrokerFailedObservation -ErrorRecord $_
    }
    $statusCode = 0
    $body = ''
    try {
        $statusCode = [int]$response.StatusCode
        $reader = New-Object System.IO.StreamReader(
            $response.GetResponseStream(), [System.Text.Encoding]::UTF8)
        try { $body = $reader.ReadToEnd() } finally { $reader.Dispose() }
    } finally {
        $response.Close()
    }
    [pscustomobject]@{ statusCode = $statusCode; body = [string]$body }
}

function Read-BaselineBrokerQueuesJson {
    # Ties the read to the validated isolated stack: Resolve-ChatAgentLoadStack refuses
    # unless rabbitmq publishes container port 15672 exactly once on 127.0.0.1 and no
    # daily-stack container is running (BP-01/AC-01). An uninitialized or mixed
    # environment therefore aborts before any request leaves this process.
    $null = Get-ChatAgentLoadContainerId 'RabbitMq'
    $password = [Environment]::GetEnvironmentVariable($BaselineBrokerPasswordVariable)
    if ([string]::IsNullOrWhiteSpace($password)) {
        throw "Broker queue observation requires $BaselineBrokerPasswordVariable."
    }
    $observation = Invoke-BaselineBrokerRequest -Request (New-BaselineBrokerRequest -Password $password)
    if ($observation.statusCode -eq 401 -or $observation.statusCode -eq 403) {
        throw 'Broker management API rejected the queue observation credentials.'
    }
    if ($observation.statusCode -ge 300 -and $observation.statusCode -lt 400) {
        throw ('Broker management API redirected the queue observation (HTTP ' +
            $observation.statusCode + '); refusing to follow it.')
    }
    if ($observation.statusCode -ne 200) {
        throw "Broker management API queue observation failed (HTTP $($observation.statusCode))."
    }
    if ([string]::IsNullOrWhiteSpace([string]$observation.body)) {
        throw 'Broker management API returned an empty queue payload.'
    }
    [string]$observation.body
}

function Get-BaselineQueueTotals {
    Resolve-BaselineQueueTotals -Json (Read-BaselineBrokerQueuesJson)
}

# One integrated baseline sample: backend CPU/memory, system free memory, RabbitMQ
# ready/unacknowledged totals, Redis active-run permits, and pending Outbox rows.
function Get-BaselineResourceSample {
    param([Parameter(Mandatory)][System.Diagnostics.Process]$Backend)

    $timestampMs = [long]([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())
    $backend.Refresh()
    # Whole milliseconds: Assert-BaselineResources requires an integral backendCpuMs,
    # so a sub-millisecond value would void an otherwise valid run at settlement.
    $backendCpuMs = [long][math]::Round($backend.TotalProcessorTime.TotalMilliseconds)
    $backendWorkingSetBytes = [long]$backend.WorkingSet64
    $logicalProcessors = [long][Environment]::ProcessorCount
    $operatingSystem = Get-CimInstance -ClassName Win32_OperatingSystem
    if ($null -eq $operatingSystem -or $null -eq $operatingSystem.FreePhysicalMemory) {
        throw 'Baseline system memory observation returned no free-memory value.'
    }
    $availableMemoryBytes = [long]$operatingSystem.FreePhysicalMemory * 1024L

    $queue = Get-BaselineQueueTotals
    $permits = Get-ChatAgentRedisCardinality
    $permits = Assert-BaselineIntegralValue -Value $permits -Label 'Baseline Redis permit observation'

    # Non-terminal Outbox rows. V7 defines PENDING -> CLAIMED -> SENT/FAILED, and
    # mapper markDiscarded lists PENDING/FAILED/CLAIMED as the still-publishable set;
    # SENT and DISCARDED are terminal.
    $pendingOutbox = Invoke-ChatAgentSqlScalar "SELECT COUNT(*) FROM t_mq_outbox WHERE status IN ('PENDING','CLAIMED','FAILED');"

    $sample = [pscustomobject]@{
        timestampMs = $timestampMs
        backendCpuMs = $backendCpuMs
        logicalProcessors = $logicalProcessors
        backendWorkingSetBytes = $backendWorkingSetBytes
        availableMemoryBytes = $availableMemoryBytes
        ready = $queue.ready
        unacknowledged = $queue.unacknowledged
        permits = $permits
        pendingOutbox = [long]$pendingOutbox
    }
    # Every sample field is evidence the settlement reader must treat as a number;
    # a null or non-integral value aborts here instead of entering resources.json.
    foreach ($property in $sample.PSObject.Properties) {
        $null = Assert-BaselineIntegralValue -Value $property.Value `
            -Label "Baseline resource sample field $($property.Name)"
    }
    return $sample
}
