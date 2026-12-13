. (Join-Path $PSScriptRoot 'load-stack-isolation.ps1')

function Get-ChatAgentPaths {
    $mavenRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\..'))
    $workspaceRoot = [System.IO.Path]::GetFullPath((Join-Path $mavenRoot '..'))
    [pscustomobject]@{
        MavenRoot = $mavenRoot
        WorkspaceRoot = $workspaceRoot
        EnvironmentFile = Join-Path $workspaceRoot 'docs\env_variables.txt'
    }
}

function Import-ChatAgentLocalEnvironment([string]$Path) {
    # BP-01 F4: this script runs as a dedicated `powershell -File` runner process,
    # so every application/vendor override inherited from the parent shell is wiped
    # from the runner first. Nothing here prints a value; only names are inspected.
    $inheritedPrefixes = @(
        'CHATAGENT_', 'SPRING_', 'CHAT_', 'SERVER_', 'MANAGEMENT_',
        'RAG_', 'MILVUS_', 'LLM_'
    )
    $inheritedExact = @(
        'JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS'
    )
    # Routing-model credentials/config/flags that are not covered by a prefix above.
    $providerPrefixes = @(
        'OPENAI_', 'ANTHROPIC_', 'DEEPSEEK_', 'GOOGLE_', 'GEMINI_',
        'AZURE_', 'QWEN_', 'MOONSHOT_', 'MINIMAX_', 'ZHIPU_', 'Z_AI_', 'BIGMODEL_'
    )
    $credentialRegex = '(^|_)(API_?KEY|ACCESS_?KEY|SECRET|TOKEN|CREDENTIAL|BASE_?URL|MODEL|ROUTING)(_|$)'
    foreach ($entry in @([Environment]::GetEnvironmentVariables().Keys)) {
        # Match relaxed Spring aliases but remove the actual inherited key.
        $name = ([string]$entry).ToUpperInvariant() -replace '[.-]', '_'
        $blocked = ($inheritedExact -contains $name) -or
            (@($inheritedPrefixes | Where-Object { $name.StartsWith($_) }).Count -gt 0) -or
            (@($providerPrefixes | Where-Object { $name.StartsWith($_) }).Count -gt 0) -or
            ($name -match $credentialRegex)
        if ($blocked) {
            [Environment]::SetEnvironmentVariable([string]$entry, $null, 'Process')
        }
    }

    if (-not (Test-Path -LiteralPath $Path)) {
        throw 'Local environment file was not found.'
    }
    $lines = @(Get-Content -LiteralPath $Path)

    # Reject mixed profiles: capacity-test and resilience-test are mutually
    # exclusive (see CapacityTestMemoryConfiguration). A shared file activating
    # both would boot an inconsistent backend, so refuse before importing.
    $profiles = New-Object System.Collections.Generic.List[string]
    foreach ($line in $lines) {
        if ($line -match '^\s*#') { continue }
        if ($line -match '(?i)(?:^|\s)(?:export\s+)?(?:SPRING_PROFILES_ACTIVE|spring\.profiles\.active)\s*=\s*([^#]+)') {
            foreach ($token in ($Matches[1] -split ',')) {
                $trimmed = $token.Trim()
                if ($trimmed) { $profiles.Add($trimmed) }
            }
        }
    }
    $profileSet = @($profiles | Sort-Object -Unique)
    if (($profileSet -contains 'capacity-test') -and ($profileSet -contains 'resilience-test')) {
        throw 'Refusing mixed load-test profiles: capacity-test and resilience-test are mutually exclusive.'
    }

    # BP-01 allowlist: only these four credentials may be injected into a test
    # backend, and only when nonempty. Anything else in the ignore file is ignored.
    $allowed = @(
        'CHATAGENT_DB_PASSWORD', 'CHATAGENT_JWT_SECRET',
        'CHATAGENT_REDIS_PASSWORD', 'CHATAGENT_RABBITMQ_PASSWORD'
    )
    foreach ($line in $lines) {
        if ($line -notmatch '^\s*[^#][^=]+=') { continue }
        $separator = $line.IndexOf('=')
        $normalizedName = $line.Substring(0, $separator).Trim()
        if ($allowed -contains $normalizedName) {
            $value = $line.Substring($separator + 1).Trim()
            if ($value) {
                [Environment]::SetEnvironmentVariable($normalizedName, $value, 'Process')
            }
        }
    }

    foreach ($key in $allowed) {
        if (-not [Environment]::GetEnvironmentVariable($key)) { throw "Missing load-test credential $key." }
    }

    # Force UTF-8 I/O for the JVM the runner later launches and pin every infra
    # host to loopback so a load test can never reach a non-local data service.
    # PostgreSQL uses the dedicated load-test host port 15432 (container 5432) so
    # the JDBC target can never resolve to the daily stack on 5432.
    [Environment]::SetEnvironmentVariable('JAVA_TOOL_OPTIONS',
        '-Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8', 'Process')
    [Environment]::SetEnvironmentVariable('SPRING_DATASOURCE_URL', 'jdbc:postgresql://127.0.0.1:15432/chatagent', 'Process')
    [Environment]::SetEnvironmentVariable('SPRING_DATA_REDIS_HOST', '127.0.0.1', 'Process')
    [Environment]::SetEnvironmentVariable('SPRING_RABBITMQ_HOST', '127.0.0.1', 'Process')
    [Environment]::SetEnvironmentVariable('MILVUS_HOST', '127.0.0.1', 'Process')
}

# Resolve the isolated chatagent-loadtest containers once per live run. Must be
# called before any observe/exec/fault helper so they address immutable ids and
# never the daily containers.
function Initialize-ChatAgentLoadStack {
    $script:ChatAgentLoadStack = $null
    $records = Get-ChatAgentContainerRecords
    $resolved = Resolve-ChatAgentLoadStack -Records $records
    $script:ChatAgentLoadStack = $resolved
    $resolved
}

function Get-ChatAgentLoadContainerId([string]$Key) {
    if (-not $script:ChatAgentLoadStack) {
        throw 'The load-test stack has not been initialized; call Initialize-ChatAgentLoadStack first.'
    }
    $id = $script:ChatAgentLoadStack[$Key]
    if (-not $id) { throw "No isolated load-test container id was resolved for '$Key'." }
    $id
}

function Get-ChatAgentLoadContainerIds {
    if (-not $script:ChatAgentLoadStack) {
        throw 'The load-test stack has not been initialized; call Initialize-ChatAgentLoadStack first.'
    }
    @($script:ChatAgentLoadStack.Values)
}

# Fault-injection guards: a service is only stop/start-able when its id belongs to
# the isolated load-test stack. The daily stack can never be reached through here.
function Stop-ChatAgentLoadStackService([string]$Key) {
    $id = Assert-ChatAgentLoadStackContainerId -Id (Get-ChatAgentLoadContainerId $Key) -AllowedIds (Get-ChatAgentLoadContainerIds)
    & (Get-ChatAgentDockerPath) stop $id | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Failed to stop the isolated load-test '$Key' container." }
}

function Start-ChatAgentLoadStackService([string]$Key) {
    $id = Assert-ChatAgentLoadStackContainerId -Id (Get-ChatAgentLoadContainerId $Key) -AllowedIds (Get-ChatAgentLoadContainerIds)
    & (Get-ChatAgentDockerPath) start $id | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Failed to start the isolated load-test '$Key' container." }
}

# Refuse to run against a shared dirty stack: permits and queues must be empty.
# A malformed queue record (missing/non-numeric counts) is refused rather than
# silently treated as zero. An empty snapshot is a valid clean state only before
# the backend declares any queues.
function Assert-ChatAgentLoadStackClean {
    $permits = Get-ChatAgentRedisCardinality
    $queues = @(Get-ChatAgentQueueSnapshot)
    if ($queues.Count -eq 1 -and $queues[0] -is [System.Array]) {
        $queues = @($queues[0])
    }
    $ready = 0L
    $unacknowledged = 0L
    foreach ($queue in $queues) {
        if ($null -eq $queue) {
            throw 'Load-test stack observation returned a malformed (null) queue record.'
        }
        $readyProperty = $queue.PSObject.Properties['messages_ready']
        $unacknowledgedProperty = $queue.PSObject.Properties['messages_unacknowledged']
        if ($null -eq $readyProperty -or $null -eq $unacknowledgedProperty) {
            throw 'Load-test stack observation returned a queue record missing message counts.'
        }
        $readyText = [string]$queue.messages_ready
        $unacknowledgedText = [string]$queue.messages_unacknowledged
        if ($readyText -notmatch '^[0-9]+$' -or $unacknowledgedText -notmatch '^[0-9]+$') {
            throw 'Load-test stack observation returned a queue record with non-numeric message counts.'
        }
        $ready += [long]$readyText
        $unacknowledged += [long]$unacknowledgedText
    }
    if ($permits -ne 0 -or $ready -ne 0 -or $unacknowledged -ne 0) {
        throw 'Load-test stack is not clean (permits or queues non-empty); refusing shared dirty state.'
    }
    $true
}

function Get-ChatAgentBackendJar([string]$MavenRoot) {
    $jar = Get-ChildItem -LiteralPath (Join-Path $MavenRoot 'bootstrap\target') -Filter '*.jar' |
        Where-Object { $_.Name -notlike '*sources*' -and $_.Name -notlike '*javadoc*' } |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    if (-not $jar) { throw 'Packaged backend jar was not found.' }
    $jar.FullName
}

function Start-ChatAgentTestBackend {
    param(
        [string]$JarPath,
        [string]$MavenRoot,
        [string]$RunDirectory,
        [int]$Port,
        [string]$LogPrefix
    )
    if (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue) {
        throw "Port $Port is already in use; refusing to take ownership."
    }
    $argument = '-jar "' + $JarPath + '" --server.port=' + $Port
    Start-Process -FilePath "$env:JAVA_HOME\bin\java.exe" `
        -ArgumentList $argument `
        -WorkingDirectory $MavenRoot `
        -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $RunDirectory "$LogPrefix.out.log") `
        -RedirectStandardError (Join-Path $RunDirectory "$LogPrefix.err.log") `
        -PassThru
}

function Wait-ChatAgentHealth([int]$Port, [int]$TimeoutSeconds = 45) {
    foreach ($attempt in 1..$TimeoutSeconds) {
        try {
            $response = Invoke-WebRequest -Uri "http://localhost:$Port/health" -UseBasicParsing -TimeoutSec 2
            if ($response.StatusCode -eq 200) { return }
        } catch {
            # Retry until the bounded startup deadline.
        }
        Start-Sleep -Seconds 1
    }
    throw "Backend on port $Port did not become healthy within $TimeoutSeconds seconds."
}

function New-ChatAgentTestIdentity {
    param([int]$Port, [int]$SessionCount, [string]$Prefix)
    $username = "$Prefix-$([guid]::NewGuid().ToString('N').Substring(0, 12))"
    $password = 'LoadTest@123456'
    $register = Invoke-RestMethod -Method Post -Uri "http://localhost:$Port/api/auth/register" `
        -ContentType 'application/json' `
        -Body (@{ username = $username; password = $password } | ConvertTo-Json)
    if ($register.code -ne 200 -or -not $register.data.accessToken) {
        throw 'Failed to create the test-owned identity.'
    }
    $token = [string]$register.data.accessToken
    $headers = @{ Authorization = "Bearer $token" }
    $sessions = foreach ($index in 1..$SessionCount) {
        $response = Invoke-RestMethod -Method Post -Uri "http://localhost:$Port/api/chat-sessions" `
            -Headers $headers -ContentType 'application/json' `
            -Body (@{ title = "$Prefix-$index" } | ConvertTo-Json)
        if ($response.code -ne 200) { throw 'Failed to create a test-owned session.' }
        [string]$response.data
    }
    [pscustomobject]@{ Username = $username; AccessToken = $token; SessionIds = @($sessions) }
}

function Invoke-ChatAgentSqlScalar([string]$Sql) {
    $containerId = Get-ChatAgentLoadContainerId 'Postgres'
    $value = & (Get-ChatAgentDockerPath) exec $containerId psql -U app -d chatagent -tAc $Sql
    if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL audit query failed.' }
    $text = ($value | Out-String).Trim()
    if (-not $text) { throw 'PostgreSQL audit query returned a blank result.' }
    # -tAc concatenates every row; a scalar audit query must yield exactly one number.
    if ($text -notmatch '^-?[0-9]+$') { throw 'PostgreSQL audit query did not return a single numeric scalar.' }
    [long]$text
}

function Invoke-ChatAgentSqlCommand([string]$Sql) {
    $containerId = Get-ChatAgentLoadContainerId 'Postgres'
    & (Get-ChatAgentDockerPath) exec $containerId psql -U app -d chatagent -v ON_ERROR_STOP=1 -c $Sql | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL cleanup command failed.' }
}

# PK049: no physical DELETE of run data; revoke refresh tokens (RedisRefreshTokenStore
# deleteByUserId semantics) then soft-delete the user.
function Get-ChatAgentVerifiedTestUserIds([string]$NameFilter) {
    $containerId = Get-ChatAgentLoadContainerId 'Postgres'
    $rows = & (Get-ChatAgentDockerPath) exec $containerId psql -U app -d chatagent -tAc "SELECT id FROM t_user WHERE $NameFilter"
    if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL test-user id query failed.' }
    @($rows | ForEach-Object { "$_".Trim() } | Where-Object { $_ } | ForEach-Object {
        if ($_ -notmatch '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$') {
            throw 'PostgreSQL returned an unverified test-user id.'
        }
        $_
    })
}

function Revoke-ChatAgentTestUserRefreshTokens([string[]]$UserIds) {
    if (-not $UserIds) { return }
    $containerId = Get-ChatAgentLoadContainerId 'Redis'
    $lua = 'local p=ARGV[1] for i=1,#KEYS do local m=redis.call([[SMEMBERS]],KEYS[i]) for _,h in ipairs(m) do redis.call([[DEL]],p..h) end redis.call([[DEL]],KEYS[i]) end return #KEYS'
    for ($start = 0; $start -lt $UserIds.Count; $start += 40) {
        $batch = @($UserIds[$start..([Math]::Min($start + 39, $UserIds.Count - 1))])
        $keys = ($batch | ForEach-Object { "auth:user:$($_):refresh-tokens" }) -join ' '
        $command = 'REDISCLI_AUTH=$REDIS_PASSWORD redis-cli EVAL ''' + $lua + ''' ' + $batch.Count + ' ' + $keys + ' auth:refresh:'
        if ($command.Length -gt 7000) { throw 'Redis revocation batch exceeds the safe command length.' }
         $reply = & (Get-ChatAgentDockerPath) exec $containerId sh -c $command
        if ($LASTEXITCODE -ne 0 -or [string]$reply -ne [string]$batch.Count) { throw 'Redis refresh-token revocation failed.' }
    }
}

function Clear-ChatAgentVerifiedTestUsers([string]$NameFilter) {
    $ids = @(Get-ChatAgentVerifiedTestUserIds $NameFilter)
    Revoke-ChatAgentTestUserRefreshTokens $ids
    if ($ids.Count -eq 0) { return }
    Invoke-ChatAgentSqlCommand "UPDATE t_user SET deleted = TRUE, status = 'DISABLED', updated_at = NOW() WHERE $NameFilter;"
}

function Remove-ChatAgentTestIdentity {
    param([int]$Port, $Identity)
    if (-not $Identity) { return }
    $username = [string]$Identity.Username
    if (($username -notmatch '^(?:entry-limit-proof|routing-resilience-proof|agent-capacity-proof)-[0-9a-f]{12}$') -and
        ($username -notmatch '^capacity-[0-9a-f]{12}-[0-9a-f]{8}-[0-9a-f]{3}$')) {
        throw 'Refusing cleanup for an unverified test identity name.'
    }
    Clear-ChatAgentVerifiedTestUsers "username = '$username'"
}

function Remove-ChatAgentTestUsersByPrefix([string]$Prefix) {
    if ($Prefix -cnotmatch '^capacity-[0-9a-f]{12}$') { throw 'Invalid generated capacity prefix.' }
    Clear-ChatAgentVerifiedTestUsers "username ~ '^$Prefix-[0-9a-f]{8}-[0-9a-f]{3}$'"
}

function Get-ChatAgentQueueSnapshot {
    $containerId = Get-ChatAgentLoadContainerId 'RabbitMq'
    $raw = @(& (Get-ChatAgentDockerPath) exec $containerId rabbitmqctl list_queues name messages_ready messages_unacknowledged --formatter json) -join "`n"
    if ($LASTEXITCODE -ne 0) { throw 'RabbitMQ queue observation failed.' }
    if (-not $raw.Trim()) { throw 'RabbitMQ queue observation returned an empty result.' }
    @($raw | ConvertFrom-Json)
}

function Get-ChatAgentRedisCardinality {
    $containerId = Get-ChatAgentLoadContainerId 'Redis'
    $execArgs = New-ChatAgentRedisCliExecArguments -ContainerId $containerId -Command 'ZCARD chatagent:agent-run:active'
    $raw = (& (Get-ChatAgentDockerPath) @execArgs) -join "`n"
    Test-ChatAgentRedisObservation -Raw $raw -ExitCode $LASTEXITCODE
}

function Get-ChatAgentMetricValue([int]$Port, [string]$MetricName, [string[]]$Tag = @()) {
    $uri = "http://127.0.0.1:$Port/actuator/metrics/$MetricName"
    if ($Tag.Count -gt 0) {
        $uri += '?' + (($Tag | ForEach-Object { 'tag=' + [uri]::EscapeDataString($_) }) -join '&')
    }
    try {
        $response = Invoke-RestMethod -Uri $uri -Method Get -TimeoutSec 5
    } catch {
        if ($_.Exception.Response.StatusCode -eq 404) { return 0.0 }
        throw
    }
    [double](($response.measurements | Measure-Object value -Sum).Sum)
}

function Get-GatlingGlobalKoPercent([string]$LogPath) {
    $requestCount = $null
    $koCount = $null
    foreach ($line in Get-Content -LiteralPath $LogPath) {
        if ($line -match '^> request count.*\|\s+([0-9,]+)\s+\|') {
            $requestCount = [long]($Matches[1] -replace ',', '')
        }
        if ($line -match '^> KO\s+([0-9,]+)') {
            $koCount = [long]($Matches[1] -replace ',', '')
        }
    }
    if ($null -eq $requestCount -or $requestCount -le 0 -or $null -eq $koCount) {
        throw 'Gatling final report does not contain parseable global request/KO counts.'
    }
    100.0 * [double]$koCount / [double]$requestCount
}

function Get-CapacityReportability {
    param(
        [string]$Purpose,
        [long]$P95Ms,
        [bool]$Drained,
        [double]$CompletionRatio,
        [double]$GatlingKoPercent,
        [long]$FinalInFlight,
        [long]$InvalidSuccessAfterFailedCheck
    )

    $operationalGatesPassed = $Drained -and $CompletionRatio -ge 0.99 -and
        $GatlingKoPercent -lt 1.0 -and $FinalInFlight -eq 0 -and
        $InvalidSuccessAfterFailedCheck -eq 0
    if (-not $operationalGatesPassed) {
        return [ordered]@{ reportable = $false; reason = 'operational-reportability-gate-failed' }
    }
    if ($Purpose -eq 'causal-ab' -and $P95Ms -gt 3000L) {
        return [ordered]@{ reportable = $false; reason = 'causal-p95-gate-failed' }
    }
    [ordered]@{ reportable = $true; reason = 'all-reportability-gates-passed' }
}

function Stop-ChatAgentOwnedProcesses([System.Collections.IEnumerable]$Processes) {
    foreach ($process in @($Processes)) {
        if ($process -and -not $process.HasExited) {
            Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue
        }
    }
}
