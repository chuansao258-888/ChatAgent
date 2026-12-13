# BP-04. Dot-source limiter-run-support.ps1 first and initialize the isolated stack.
function Get-TurnDatabaseEvidence([string]$Sql) {
    $id = Get-ChatAgentLoadContainerId 'Postgres'
    # COPY via stdin avoids argv limits and keeps identifiers off the command line.
    # Do not reproduce psql diagnostics, which can include a failing COPY row.
    try {
        $rows = $Sql | & (Get-ChatAgentDockerPath) exec -i $id psql -X -qAt -v ON_ERROR_STOP=1 -U app -d chatagent 2>$null
        if ($LASTEXITCODE -ne 0) { throw 'psql' }
    } catch { throw 'BP-04 isolated PostgreSQL snapshot failed.' }
    $rows
}

function Test-Bp04ElapsedMs {
    param($Value)
    ($Value -is [int] -or $Value -is [long]) -and $Value -ge 0
}

# The client budget can expire before any matched frame arrives: the request hung or errored
# past 30 s with nothing observed. That shape is a timeout, not a request error.
function Test-Bp04UnobservedTimeout {
    param($Row)
    ($Row.sse -ceq 'NOT_OBSERVED' -and !$Row.hasContent -and $null -eq $Row.firstTextMs -and
        $null -eq $Row.doneMs -and (Test-Bp04ElapsedMs $Row.httpMs) -and $Row.httpMs -ge 30000)
}

# BP-D11: a stream that ended without content is measurable only in this exact client shape.
function Test-Bp04DeliveryFailureShape {
    param($Row)
    ($Row.outcome -ceq 'terminalFailed' -and $Row.http -ceq 'OK' -and $Row.sse -ceq 'DONE_WITHOUT_CONTENT' -and
        !$Row.hasContent -and $null -eq $Row.firstTextMs -and $null -eq $Row.doneMs)
}

function Invoke-TurnReconciliation {
    param([Parameter(Mandatory)][string]$RunDir, [Parameter(Mandatory)][string]$Prefix)
    $ErrorActionPreference = 'Stop'
    if ($Prefix -cnotmatch '\Acapacity-[0-9a-f]{12}\z') { throw 'BP-04 invalid run prefix.' }
    try {
        $clock = Get-Content -LiteralPath (Join-Path $RunDir 'injection.json') -Encoding UTF8 -Raw | ConvertFrom-Json
        $lines = [IO.File]::ReadAllLines((Join-Path $RunDir 'turn-ledger.jsonl'))
    } catch { throw 'BP-04 missing or malformed injection or turn ledger.' }
    if (!$lines.Count -or $clock.setupFailed -ne 0 -or $clock.entered -ne $lines.Count -or $clock.submitted -ne $lines.Count) {
        throw 'BP-04 setup failures or incomplete submitted denominator.'
    }
    # CapacityLedger is the sole authority for the evidence vocabulary.
    if ($clock.runId -cne $Prefix -or $clock.schemaVersion -ne 1 -or $clock.workloadVersion -cne 'single-turn-closed-v4') {
        throw 'BP-04 injection clock from another run or workload.'
    }

    $expected = @{}
    $copy = [Text.StringBuilder]::new()
    $counts = [ordered]@{submitted=$lines.Count; successful=0; terminalFailed=0; timedOut=0; interrupted=0; finalInFlight=0;
        deliveryFailed=0; durableSuccessful=0}
    foreach ($line in $lines) {
        try { $r = ConvertFrom-Json -InputObject $line }
        catch { throw 'BP-04 malformed ledger row.' }
        # Only strict ASCII synthetic identifiers are interpolated into COPY.
        if ($r.sessionId -isnot [string] -or $r.sessionId -cnotmatch '\A[0-9]{1,19}\z' -or
            $r.turnId -isnot [string] -or $r.turnId -cnotmatch '\A[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\z' -or
            $r.username -isnot [string] -or $r.username -cnotmatch "\A$Prefix-[0-9a-f]{8}-[0-9a-f]{3}\z") {
            throw 'BP-04 invalid or foreign generated identifier.'
        }
        if ($r.runId -cne $Prefix -or $r.schemaVersion -ne 1 -or $r.workloadVersion -cne 'single-turn-closed-v4') {
            throw 'BP-04 ledger row from another run or workload.'
        }
        $key = "$($r.sessionId):$($r.turnId)"
        if ($expected.ContainsKey($key)) { throw 'BP-04 duplicate submitted turn.' }
        if ($r.outcome -cnotin 'successful','terminalFailed','timedOut') { throw 'BP-04 interrupted, pending or unknown turn.' }
        if ($r.http -cnotin 'OK','ERROR' -or $r.hasContent -isnot [bool] -or
            $r.sse -cnotin 'SUCCESS','TIMEOUT','AI_ERROR','TURN_ROLLBACK','NOT_OBSERVED','DONE_WITHOUT_CONTENT') {
            throw 'BP-04 invalid HTTP or SSE evidence.'
        }
        if ($r.sse -ceq 'DONE_WITHOUT_CONTENT' -and !(Test-Bp04DeliveryFailureShape $r)) {
            throw 'BP-04 invalid delivery-failure evidence.'
        }
        if ($r.outcome -ceq 'successful') {
            if ($r.http -cne 'OK' -or $r.sse -cne 'SUCCESS' -or !$r.hasContent) { throw 'BP-04 invalid success candidate.' }
            foreach ($ms in $r.httpMs,$r.firstTextMs,$r.doneMs) {
                if (($ms -isnot [int] -and $ms -isnot [long]) -or $ms -lt 0 -or $ms -gt 30000) {
                    throw 'BP-04 success without valid client timings.'
                }
            }
            if ($r.doneMs -lt $r.firstTextMs) { throw 'BP-04 completion precedes first text.' }
        } elseif ($r.sse -ceq 'SUCCESS' -or (($r.outcome -ceq 'timedOut') -ne (($r.sse -ceq 'TIMEOUT') -or (Test-Bp04UnobservedTimeout $r)))) {
            throw 'BP-04 inconsistent terminal evidence.'
        }
        $counts[$r.outcome]++
        $expected[$key] = $r
        [void]$copy.AppendLine("$($r.sessionId)`t$($r.turnId)`t$($r.username)")
    }

    $sql = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'turn-reconciliation.sql') -Raw -Encoding UTF8
    $sql = $sql.Replace('__PREFIX__', $Prefix).Replace('__COPY_ROWS__', $copy.ToString().TrimEnd())
    # PostgreSQL COPY rejects a CR inside a data line, so the composed statement is LF-only.
    $sql = $sql.Replace("`r`n", "`n").Replace("`r", "`n")
    foreach ($raw in (Get-TurnDatabaseEvidence -Sql $sql)) {
        try { $db = ConvertFrom-Json -InputObject $raw }
        catch { throw 'BP-04 malformed PostgreSQL evidence.' }
        $key = "$($db.sessionId):$($db.turnId)"
        $candidate = $expected[$key]
        if (!$candidate -or $db.username -cne $candidate.username) { throw 'BP-04 extra, duplicate or foreign database key.' }
        $expected.Remove($key)
        if ($db.outboxes -ne 1 -or $db.sent -ne 1) { throw 'BP-04 missing, duplicate or inconsistent agent.run dispatch.' }
        if ($db.metrics -ne 1 -or $db.sameUser -ne $true -or $db.status -cnotin 'SUCCESS','PARTIAL','BLOCKED','ERROR') {
            throw 'BP-04 missing, duplicate or inconsistent consumer metric.'
        }
        if ($db.status -ceq 'SUCCESS') {
            if ($db.users -ne 1 -or $db.assistants -ne 1 -or $db.nonblank -ne 1 -or $db.messages -ne 2 -or $db.completed -ne 2) {
                throw 'BP-04 successful metric without exactly one complete question and answer.'
            }
            $counts.durableSuccessful++
            # A durable success after a client timeout never changes the client denominator.
            if ($candidate.outcome -ceq 'terminalFailed') {
                # BP-D11: full durable SUCCESS rescues this shape into deliveryFailed, never into successful.
                if (!(Test-Bp04DeliveryFailureShape $candidate)) { throw 'BP-04 contradictory terminal result.' }
                $counts.deliveryFailed++
            }
        } elseif ((Test-Bp04DeliveryFailureShape $candidate) -or $candidate.outcome -ceq 'successful') {
            throw 'BP-04 candidate rejected by consumer status.'
        }
    }
    if ($expected.Count) { throw "BP-04 missing evidence for $($expected.Count) submitted turns." }
    [pscustomobject]$counts
}
