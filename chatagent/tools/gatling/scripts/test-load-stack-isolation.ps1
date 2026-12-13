# BP-01 offline isolation contract. It never invokes Docker: it drives the pure
# helpers with synthetic records and asserts each abort condition, the fault-id
# guard, redis auth handling, secret containment and the capacity snapshot check.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'limiter-run-support.ps1')

$pass = 0
$failures = [System.Collections.Generic.List[string]]::new()

function Assert-Throws([string]$Name, [scriptblock]$Body) {
    $threw = $false
    try { & $Body | Out-Null } catch { $threw = $true }
    if ($threw) { $script:pass++ } else { $script:failures.Add("expected abort: $Name") }
}

function Assert-True([string]$Name, [bool]$Condition) {
    if ($Condition) { $script:pass++ } else { $script:failures.Add("expected pass: $Name") }
}

function New-FakeRecord {
    param([string]$Id, [string]$Name, [string]$Image, [string]$State,
          [string]$Project, [string]$Service, [int[]]$Ports, [string[]]$Ips, [int[]]$HostPorts)
    $bindings = @()
    for ($index = 0; $index -lt $Ports.Count; $index++) {
        $hostPort = $Ports[$index]
        if ($HostPorts -and $HostPorts.Count -gt $index) { $hostPort = $HostPorts[$index] }
        $bindings += [pscustomobject]@{ContainerPort=$Ports[$index]; HostPort=$hostPort; HostIp=$Ips[0]}
    }
    [pscustomobject]@{
        Id = $Id; Name = $Name; Image = $Image; State = $State
        Project = $Project; Service = $Service
        PortBindings = $bindings
    }
}

$pgId = ('a' * 60) + '0001'
$redisId = ('b' * 60) + '0002'
$rabbitId = ('c' * 60) + '0003'
$dailyId = ('d' * 60) + '0004'

function Get-HealthyRecords {
    @(
        (New-FakeRecord $pgId 'chatagent-loadtest-postgres' 'postgres:16-alpine' 'running' 'chatagent-loadtest' 'postgres' @(5432) @('127.0.0.1') @(15432))
        (New-FakeRecord $redisId 'chatagent-loadtest-redis' 'redis:7-alpine' 'running' 'chatagent-loadtest' 'redis' @(6379) @('127.0.0.1'))
        (New-FakeRecord $rabbitId 'chatagent-loadtest-rabbitmq' 'rabbitmq:3.13-management-alpine' 'running' 'chatagent-loadtest' 'rabbitmq' @(5672, 15672) @('127.0.0.1'))
    )
}

$resolved = Resolve-ChatAgentLoadStack -Records (Get-HealthyRecords)
Assert-True 'healthy stack resolves three ids' ($resolved.Count -eq 3 -and $resolved.Postgres -eq $pgId -and $resolved.Redis -eq $redisId -and $resolved.RabbitMq -eq $rabbitId)
$pgBindings = @(Get-HealthyRecords)[0].PortBindings
Assert-True 'healthy postgres pairs dedicated host port 15432 with container port 5432' (
    $pgBindings.Count -eq 1 -and $pgBindings[0].ContainerPort -eq 5432 -and $pgBindings[0].HostPort -eq 15432 -and $pgBindings[0].HostIp -eq '127.0.0.1')

Assert-Throws 'wrong image is rejected' {
    $records = Get-HealthyRecords
    $records[1].Image = 'redis:6-alpine'
    Resolve-ChatAgentLoadStack -Records $records
}
Assert-Throws 'missing service is rejected' {
    Resolve-ChatAgentLoadStack -Records (@(Get-HealthyRecords) | Where-Object { $_.Service -ne 'redis' })
}
Assert-Throws 'duplicate service (mixed profile) is rejected' {
    $records = @(Get-HealthyRecords)
    $records += (New-FakeRecord (('e' * 60) + '0005') 'dup-redis' 'redis:7-alpine' 'running' 'chatagent-loadtest' 'redis' @(6379) @('127.0.0.1'))
    Resolve-ChatAgentLoadStack -Records $records
}
Assert-Throws 'wrong bound port is rejected' {
    $records = Get-HealthyRecords
    $records[0].PortBindings[0].HostPort = 5433
    Resolve-ChatAgentLoadStack -Records $records
}
Assert-Throws 'postgres republished on the daily-stack host port 5432 is rejected' {
    $records = Get-HealthyRecords
    $records[0].PortBindings[0].HostPort = 5432
    Resolve-ChatAgentLoadStack -Records $records
}
Assert-Throws 'postgres publishing 5432 alongside the dedicated 15432 pair is rejected' {
    $records = Get-HealthyRecords
    $records[0].PortBindings += [pscustomobject]@{ContainerPort=5432; HostPort=5432; HostIp='127.0.0.1'}
    Resolve-ChatAgentLoadStack -Records $records
}
Assert-Throws 'non-loopback host address is rejected' {
    $records = Get-HealthyRecords
    $records[1].PortBindings[0].HostIp = '10.0.0.5'
    Resolve-ChatAgentLoadStack -Records $records
}
Assert-Throws 'running daily stack aborts the load-test guard' {
    $records = @(Get-HealthyRecords)
    $records += (New-FakeRecord $dailyId 'chatagent-redis' 'redis:7' 'running' 'chatagent' 'redis' @(6379) @('127.0.0.1'))
    Resolve-ChatAgentLoadStack -Records $records
}
Assert-Throws 'truncated container id is rejected' {
    $records = Get-HealthyRecords
    $records[0].Id = 'abc123'
    Resolve-ChatAgentLoadStack -Records $records
}

$allowed = @($pgId, $redisId, $rabbitId)
$dailyRejected = $false
try { Assert-ChatAgentLoadStackContainerId -Id $dailyId -AllowedIds $allowed | Out-Null } catch { $dailyRejected = $true }
Assert-True 'fault guard refuses a daily container id' $dailyRejected
Assert-True 'fault guard accepts a load-test container id' ((Assert-ChatAgentLoadStackContainerId -Id $redisId -AllowedIds $allowed) -eq $redisId)

Assert-Throws 'redis NOAUTH reply aborts' { Test-ChatAgentRedisObservation -Raw 'NOAUTH Authentication required.' -ExitCode 0 | Out-Null }
Assert-Throws 'redis transport failure aborts' { Test-ChatAgentRedisObservation -Raw '0' -ExitCode 1 | Out-Null }
Assert-Throws 'redis empty reply aborts' { Test-ChatAgentRedisObservation -Raw '   ' -ExitCode 0 | Out-Null }
Assert-Throws 'redis non-numeric reply aborts' { Test-ChatAgentRedisObservation -Raw 'ERR wrongtype' -ExitCode 0 | Out-Null }
Assert-True 'redis zero reply is parsed' ((Test-ChatAgentRedisObservation -Raw '0' -ExitCode 0) -eq 0)
Assert-True 'redis numeric reply is parsed' ((Test-ChatAgentRedisObservation -Raw ' 3 ' -ExitCode 0) -eq 3)

$execArgs = New-ChatAgentRedisCliExecArguments -ContainerId $redisId -Command 'PING'
$joined = $execArgs -join ' '
Assert-True 'redis auth delegates to container env' ($joined.Contains('REDISCLI_AUTH=$REDIS_PASSWORD'))
Assert-True 'redis exec carries no inline secret value' (-not $joined.Contains('CHATAGENT_REDIS_PASSWORD'))
Assert-True 'shell receives one complete redis command' ($execArgs.Count -eq 5 -and $execArgs[4].EndsWith('redis-cli PING'))
Assert-Throws 'wildcard binding' {
    $records = Get-HealthyRecords
    $records[0].PortBindings[0].HostIp = '0.0.0.0'
    Resolve-ChatAgentLoadStack $records
}
Assert-Throws 'wrong internal port' {
    $records = Get-HealthyRecords
    $records[1].PortBindings[0].ContainerPort = 6378
    Resolve-ChatAgentLoadStack $records
}
function Get-ChatAgentRedisCardinality { 0 }
function Get-ChatAgentQueueSnapshot { [pscustomobject]@{ messages_ready=0; messages_unacknowledged=1 } }
Assert-Throws 'in-flight deliveries' { Assert-ChatAgentLoadStackClean }
Assert-Throws 'empty cleanup prefix' { Remove-ChatAgentTestUsersByPrefix 'capacity' }
function Clear-ChatAgentVerifiedTestUsers([string]$NameFilter) { $NameFilter }
Assert-True 'cleanup bound to generated run' ((Remove-ChatAgentTestUsersByPrefix 'capacity-0123456789ab').Contains('^capacity-0123456789ab-'))
$shortIdRejected = $false
try { New-ChatAgentRedisCliExecArguments -ContainerId 'abc123' -Command 'PING' | Out-Null } catch { $shortIdRejected = $true }
Assert-True 'redis exec requires a full container id' $shortIdRejected

$secretSentinel = 'TOP-SECRET-MUST-NOT-LEAK'
$tmp = Join-Path $env:TEMP ('chatagent-isolation-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $tmp | Out-Null
try {
    $config = Join-Path $tmp 'fixture.env'
    $env:CHATAGENT_DEEPSEEK_API_KEY = $secretSentinel
    $env:SPRING_APPLICATION_JSON = $secretSentinel
    $env:SPRING_DATA_REDIS_HOST = 'external.invalid'
    $aliases = @('spring.rabbitmq.addresses', 'spring.ai.openai.api-key', 'spring-data-redis-url')
    foreach ($aliasName in $aliases) {
        [Environment]::SetEnvironmentVariable($aliasName, $secretSentinel, 'Process')
    }
    @('CHATAGENT_DB_PASSWORD','CHATAGENT_REDIS_PASSWORD','CHATAGENT_RABBITMQ_PASSWORD','CHATAGENT_JWT_SECRET') |
        ForEach-Object { "$_=fixture" } | Set-Content -LiteralPath $config
    Add-Content -LiteralPath $config -Value "CHATAGENT_ZAI_CODING_API_KEY=$secretSentinel"
    $output = Import-ChatAgentLocalEnvironment $config | Out-String
    foreach ($aliasName in $aliases) {
        Assert-True "remove inherited alias $aliasName" ($null -eq [Environment]::GetEnvironmentVariable($aliasName))
    }
    Assert-True 'secret and environment isolation' (-not $env:CHATAGENT_DEEPSEEK_API_KEY -and
        -not $env:CHATAGENT_ZAI_CODING_API_KEY -and -not $env:SPRING_APPLICATION_JSON -and
        $env:SPRING_DATA_REDIS_HOST -eq '127.0.0.1' -and $env:CHATAGENT_REDIS_PASSWORD -eq 'fixture' -and
        -not $output.Contains($secretSentinel))
    Set-Content -LiteralPath $config -Value 'CHATAGENT_DB_PASSWORD=fixture'
    Assert-Throws 'missing credentials' { Import-ChatAgentLocalEnvironment $config }
    $logPath = Join-Path $tmp 'backend.out.log'
    $json = '{"profile":"capacity-test","agentConcurrency":5,"agentPrefetch":5,"hikariMaximumPoolSize":10,"outboxPollIntervalMs":500,"outboxBatchSize":10,"mockTtftMs":100,"mockStreamTotalMs":200,"entryEnabled":false,"agentRunEnabled":false}'
    Set-Content -LiteralPath $logPath -Value ("[main] BP_CAPACITY_CONFIG " + $json)
    $snapshot = Get-ChatAgentCapacityConfigFromLog $logPath
    $intended = @{
        profile = 'capacity-test'; agentConcurrency = 5; agentPrefetch = 5
        hikariMaximumPoolSize = 10; outboxPollIntervalMs = 500; outboxBatchSize = 10
        mockTtftMs = 100; mockStreamTotalMs = 200; entryEnabled = $false; agentRunEnabled = $false
    }
    $fields = @($intended.Keys)
    $clean = @(Test-ChatAgentCapacityConfigSnapshot -Actual $snapshot -Intended $intended -Fields $fields)
    Assert-True 'matching capacity snapshot passes' ($clean.Count -eq 0)
    $intended['agentPrefetch'] = 20
    $mismatch = @(Test-ChatAgentCapacityConfigSnapshot -Actual $snapshot -Intended $intended -Fields $fields)
    Assert-True 'prefetch mismatch is reported' ($mismatch.Count -eq 1 -and $mismatch[0].Contains('agentPrefetch'))
    $intended.Remove('mockTtftMs')
    $missing = @(Test-ChatAgentCapacityConfigSnapshot -Actual $snapshot -Intended $intended -Fields ($fields + @('entryEnabledUnknown')))
    Assert-True 'unknown field is reported missing' (@($missing | Where-Object { $_.Contains('entryEnabledUnknown') }).Count -eq 1)

    $emptyLog = Join-Path $tmp 'empty.out.log'
    Set-Content -LiteralPath $emptyLog -Value ("[main] startup complete " + $secretSentinel)
    $noMarker = $false
    try { Get-ChatAgentCapacityConfigFromLog $emptyLog | Out-Null } catch { $noMarker = $true }
    Assert-True 'absent capacity snapshot marker aborts' $noMarker
} finally {
    Remove-Item -LiteralPath $tmp -Recurse -Force -ErrorAction SilentlyContinue
}

foreach ($failure in $failures) { Write-Output ('FAIL ' + $failure) }
Write-Output ("BP-01 isolation checks passed: " + $pass + ", failed: " + $failures.Count)
if ($failures.Count -gt 0) { throw 'Isolation checks failed.' }
