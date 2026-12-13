# BP-01 load-test stack isolation.
# The pure functions in this file operate on caller-supplied records so they can
# be verified offline (see test-load-stack-isolation.ps1). The Docker wrappers
# collect the same records from the local engine and never touch the daily stack.

$script:ChatAgentLoadStackProject = 'chatagent-loadtest'
$script:ChatAgentDailyStackProject = 'chatagent'

# Each port entry is an explicit container-port -> host-port pair that must be
# published exactly once on 127.0.0.1, with no additional published port. The
# dedicated PostgreSQL host port 15432 (container 5432) keeps a capacity run away
# from the daily stack's 5432 listener; the remaining services stay identity-paired.
$script:ChatAgentLoadStackDefinition = [ordered]@{
    Postgres = @{ Service = 'postgres'; Image = 'postgres:16-alpine'; Ports = @(
            @{ ContainerPort = 5432; HostPort = 15432 }) }
    Redis    = @{ Service = 'redis';    Image = 'redis:7-alpine';     Ports = @(
            @{ ContainerPort = 6379; HostPort = 6379 }) }
    RabbitMq = @{ Service = 'rabbitmq'; Image = 'rabbitmq:3.13-management-alpine'; Ports = @(
            @{ ContainerPort = 5672;  HostPort = 5672 }
            @{ ContainerPort = 15672; HostPort = 15672 }) }
}

function Get-ChatAgentLoadStackDefinition { $script:ChatAgentLoadStackDefinition }

# Pure isolation decision. Returns an ordered map of service key -> immutable
# full container id, or aborts on any unsafe condition. Never stops or mutates
# the daily stack; it only reports and refuses.
function Resolve-ChatAgentLoadStack {
    param([object[]]$Records)
    $definition = $script:ChatAgentLoadStackDefinition

    $daily = @($Records | Where-Object {
            $_.Project -eq $script:ChatAgentDailyStackProject -and $_.State -eq 'running'
        })
    if ($daily.Count -gt 0) {
        throw ('Refusing load-test isolation while the daily stack is running (' +
            (($daily | ForEach-Object { $_.Name }) -join ',') +
            '); stop it manually, never automatically.')
    }

    $resolved = [ordered]@{}
    foreach ($key in $definition.Keys) {
        $spec = $definition[$key]
        $candidates = @($Records | Where-Object {
                $_.Project -eq $script:ChatAgentLoadStackProject -and $_.Service -eq $spec.Service
            })
        $running = @($candidates | Where-Object { $_.State -eq 'running' })
        if ($running.Count -eq 0) {
            throw "The load-test stack is missing a running '$($spec.Service)' container."
        }
        if ($running.Count -gt 1) {
            throw "Conflicting duplicate '$($spec.Service)' containers in the load-test stack."
        }
        $record = $running[0]
        if ($record.Image -ne $spec.Image) {
            throw "Load-test '$($spec.Service)' image '$($record.Image)' does not match the expected '$($spec.Image)'."
        }
        if ($record.Id -notmatch '^[0-9a-f]{64}$') {
            throw "Load-test '$($spec.Service)' did not expose an immutable full container id."
        }
        foreach ($binding in @($record.PortBindings)) {
            if ([string]$binding.HostIp -ne '127.0.0.1') {
                throw "Load-test '$($spec.Service)' is bound to host address '$($binding.HostIp)'; only an exact 127.0.0.1 loopback binding is allowed."
            }
        }
        # Enforce the definition as an exact set: every declared container->host pair
        # must appear exactly once, and no undeclared published port may exist. A
        # postgres container republishing the daily-stack host port 5432 (instead of,
        # or in addition to, the dedicated 15432 pair) is therefore refused.
        $pairedTotal = 0
        foreach ($pair in @($spec.Ports)) {
            $paired = @($record.PortBindings | Where-Object {
                    $_.ContainerPort -eq $pair.ContainerPort -and $_.HostPort -eq $pair.HostPort -and
                    [string]$_.HostIp -eq '127.0.0.1'
                })
            if ($paired.Count -ne 1) {
                throw ('Load-test ''' + $spec.Service + ''' must publish container port ' +
                    $pair.ContainerPort + ' exactly once to host port ' + $pair.HostPort +
                    ' on 127.0.0.1; found ' + $paired.Count + ' matching binding(s).')
            }
            $pairedTotal += 1
        }
        if (@($record.PortBindings).Count -ne $pairedTotal) {
            throw ('Load-test ''' + $spec.Service + ''' publishes host ports beyond the ' +
                'isolated container-port mapping definition.')
        }
        $resolved[$key] = $record.Id
    }
    $resolved
}

# Guard used by fault runners: an id is only operable if it is in the resolved
# load-test set. Any daily or unknown id is rejected so fault injection can never
# reach the shared local stack.
function Assert-ChatAgentLoadStackContainerId {
    param([string]$Id, [string[]]$AllowedIds)
    if (-not $Id) { throw 'A container id is required for a guarded Docker operation.' }
    if (@($AllowedIds) -notcontains $Id) {
        throw 'Refusing to operate on a container outside the isolated load-test stack.'
    }
    $Id
}

# Build the redis-cli exec argument list. Authentication is delegated to the
# container's own REDIS_PASSWORD environment variable, so no secret value is
# ever placed in a command string. The shell variable is expanded unquoted on
# purpose: embedded double quotes survive PowerShell 5.1 native-arg quoting
# unreliably, and container passwords contain no whitespace.
function New-ChatAgentRedisCliExecArguments {
    param([string]$ContainerId, [string]$Command)
    if ($ContainerId -notmatch '^[0-9a-f]{64}$') {
        throw 'redis-cli requires an immutable full container id.'
    }
    @(
        'exec', $ContainerId, 'sh', '-c',
        ('REDISCLI_AUTH=$REDIS_PASSWORD redis-cli ' + $Command)
    )
}

# Interpret a redis-cli observation, aborting on transport errors, empty output,
# or an authentication failure. Returns the integer reply.
function Test-ChatAgentRedisObservation {
    param([string]$Raw, [int]$ExitCode)
    if ($ExitCode -ne 0) { throw 'Redis permit observation command failed.' }
    $text = [string]$Raw
    if ($text -match 'NOAUTH|Authentication required') {
        throw 'Redis rejected the container credentials (NOAUTH).'
    }
    $trimmed = $text.Trim()
    if (-not $trimmed) { throw 'Redis permit observation returned an empty reply.' }
    if ($trimmed -notmatch '^[0-9]+$') { throw 'Invalid Redis permit observation.' }
    [long]$trimmed
}

# Read the backend BP_CAPACITY_CONFIG whitelist snapshot from a log file.
function Get-ChatAgentCapacityConfigFromLog {
    param([string]$LogPath)
    $match = Select-String -LiteralPath $LogPath -Pattern 'BP_CAPACITY_CONFIG' | Select-Object -Last 1
    if (-not $match) { throw 'Backend did not emit a BP_CAPACITY_CONFIG snapshot.' }
    $line = [string]$match.Line
    $marker = 'BP_CAPACITY_CONFIG'
    $json = $line.Substring($line.IndexOf($marker) + $marker.Length).Trim()
    if (-not $json) { throw 'BP_CAPACITY_CONFIG snapshot is empty.' }
    $parsed = $json | ConvertFrom-Json
    $result = @{}
    foreach ($property in $parsed.PSObject.Properties) {
        $result[$property.Name] = $property.Value
    }
    $result
}

# Compare a parsed snapshot to the intended values. Case-insensitive on scalars.
# Returns a list of mismatch descriptions (empty when aligned).
function Test-ChatAgentCapacityConfigSnapshot {
    param([hashtable]$Actual, [hashtable]$Intended, [string[]]$Fields)
    $mismatches = @()
    foreach ($field in $Fields) {
        if (-not $Actual.ContainsKey($field)) { $mismatches += "$field : missing from snapshot"; continue }
        $actualText = ([string]$Actual[$field]).ToLowerInvariant()
        $intendedText = ([string]$Intended[$field]).ToLowerInvariant()
        if ($actualText -ne $intendedText) {
            $mismatches += ($field + ' : expected ' + $intendedText + ' actual ' + $actualText)
        }
    }
    $mismatches
}

# ---- Docker-backed collectors (require a running local engine) ----

function Get-ChatAgentDockerPath {
    if ($script:ChatAgentDockerPath) { return $script:ChatAgentDockerPath }
    $command = Get-Command docker -ErrorAction SilentlyContinue
    if (-not $command) {
        throw 'The docker executable was not found; live load-test runs require the local Docker engine.'
    }
    $script:ChatAgentDockerPath = $command.Source
    $command.Source
}

function Get-ChatAgentContainerRecords {
    $docker = Get-ChatAgentDockerPath
    Assert-ChatAgentLocalDockerEngine

    # docker ps cannot index .Labels on label-less containers, so list ids only
    # and read each selected field via docker inspect with double-quote-free
    # templates (backtick string literals survive Windows PowerShell 5.1).
    $ids = @(& $docker ps -a --no-trunc --format '{{.ID}}' 2>$null)
    if ($LASTEXITCODE -ne 0) { throw 'Local docker container listing failed; refusing to proceed.' }

    $records = foreach ($id in $ids) {
        $id = ([string]$id).Trim()
        if (-not $id) { continue }
        $meta = (@(& $docker inspect --format '{{.Name}}|{{.Config.Image}}|{{.State.Status}}|{{index .Config.Labels `com.docker.compose.project`}}|{{index .Config.Labels `com.docker.compose.service`}}' $id 2>$null) -join '')
        if ($LASTEXITCODE -ne 0 -or -not $meta) { throw 'Docker inspection failed.' }
        $parts = $meta -split '\|'
        if ($parts.Count -ne 5) { throw 'Docker returned incomplete identity data.' }
        $project = $parts[3].Trim()
        if ($project -ne $script:ChatAgentLoadStackProject -and $project -ne $script:ChatAgentDailyStackProject) { continue }
        [pscustomobject]@{
            Id           = $id
            Name         = ([string]$parts[0]).Trim().TrimStart('/')
            Image        = ([string]$parts[1]).Trim()
            State        = ([string]$parts[2]).Trim()
            Project      = $project
            Service      = ([string]$parts[4]).Trim()
            PortBindings = @()
        }
    }

    foreach ($record in $records) {
        if ($record.Project -ne $script:ChatAgentLoadStackProject -or $record.State -ne 'running') { continue }
        $portsJson = (@(& $docker inspect --format '{{json .NetworkSettings.Ports}}' $record.Id 2>$null) -join '').Trim()
        if ($LASTEXITCODE -ne 0 -or -not $portsJson -or $portsJson -eq 'null') { throw 'Docker returned incomplete binding data.' }
        $map = $portsJson | ConvertFrom-Json
        foreach ($property in $map.PSObject.Properties) {
            if (-not $property.Name.EndsWith('/tcp')) { continue }
            $containerPort = [int]($property.Name -split '/')[0]
            foreach ($binding in @($property.Value)) {
                if ($null -eq $binding -or -not $binding.HostPort) { continue }
                $record.PortBindings += [pscustomobject]@{
                    ContainerPort = $containerPort
                    HostPort      = [int]$binding.HostPort
                    HostIp        = [string]$binding.HostIp
                }
            }
        }
    }
    $records
}

# Reject any Docker endpoint that is not the local engine socket. DOCKER_HOST
# wins over the context, so both are checked; remote (tcp://, ssh://, etc.) or
# unresolvable endpoints abort before any container is touched.
function Assert-ChatAgentLocalDockerEngine {
    $docker = Get-ChatAgentDockerPath
    $endpoints = @()
    if ($env:DOCKER_HOST) { $endpoints += $env:DOCKER_HOST }
    $contextHost = (@(& $docker context inspect --format '{{.Endpoints.docker.Host}}' 2>$null) -join '').Trim()
    if ($LASTEXITCODE -ne 0) { throw 'Unable to resolve the active docker context endpoint; refusing to proceed.' }
    if (-not $contextHost) { throw 'Empty Docker endpoint.' }
    $endpoints += $contextHost
    foreach ($endpoint in $endpoints) {
        if ($endpoint -notmatch '^(npipe://|unix://)') {
            throw "Refusing load-test isolation against a non-local docker endpoint."
        }
    }
}
