# BP-05 offline accounting contract. Drives Get-BaselineAccounting against
# synthetic run directories only: window boundaries, tail completions,
# nearest-rank percentile gates, failure denominators and every evidence
# corruption abort. No backend, services, secrets or network access.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'baseline-accounting.ps1')

$pass = 0
$failures = [System.Collections.Generic.List[string]]::new()
$T0 = [long]1735000000000
$testRoot = Join-Path $env:TEMP ('chatagent-baseline-accounting-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force -Path $testRoot | Out-Null

function Assert-True([string]$Name, $Condition) {
    if ($Condition) { $script:pass++ } else { $script:failures.Add("expected pass: $Name") }
}

function Assert-Equal([string]$Name, $Expected, $Actual) {
    if ($Expected -eq $Actual) { $script:pass++ } else { $script:failures.Add("$Name expected '$Expected' got '$Actual'") }
}

function Assert-Throws([string]$Name, [scriptblock]$Body) {
    $threw = $false
    try { & $Body | Out-Null } catch { $threw = $true }
    if ($threw) { $script:pass++ } else { $script:failures.Add("expected abort: $Name") }
}

function Assert-NoThrow([string]$Name, [scriptblock]$Body) {
    try { & $Body | Out-Null; $script:pass++ } catch { $script:failures.Add("expected accept: $Name ($_)" ) }
}

function New-LedgerLine {
    param([string]$TurnId, [long]$SubmittedMs = $T0, [object]$HttpMs = 50, [object]$FirstTextMs = 90,
          [object]$DoneMs = 200, [string]$Http = 'OK', [string]$Sse = 'SUCCESS',
          [bool]$HasContent = $true, [string]$Outcome = 'successful')
    $row = [ordered]@{
        sessionId = "session-$TurnId"; turnId = $TurnId; username = "bp05-user-$TurnId"
        submittedMs = $SubmittedMs; httpMs = $HttpMs; firstTextMs = $FirstTextMs; doneMs = $DoneMs
        http = $Http; sse = $Sse; hasContent = $HasContent; outcome = $Outcome
    }
    return ($row | ConvertTo-Json -Compress)
}

function New-RunDir {
    param([string[]]$Lines, [int]$Seconds = 60, [int]$Users = 5, [long]$StartMs = $T0,
          [long]$LastMs = -1, [long]$Entered = -1, [long]$SetupFailed = 0,
          [long]$Submitted = -1, [object[]]$Active = $null, [bool]$Sustained = $true)
    $dir = Join-Path $testRoot ([guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $nonBlank = @($Lines | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
    if ($nonBlank.Count -eq 0) { $linesToWrite = @('') } else { $linesToWrite = $nonBlank }
    Set-Content -LiteralPath (Join-Path $dir 'turn-ledger.jsonl') -Value $linesToWrite -Encoding ascii
    $effectiveSubmitted = if ($Submitted -ge 0) { $Submitted } else { $nonBlank.Count }
    # AC-05 (BP-B03): a sustained closed curve re-enters more users than the width.
    $effectiveEntered = if ($Entered -ge 0) { $Entered }
        elseif ($Sustained) { $effectiveSubmitted + $SetupFailed + $Users }
        else { $effectiveSubmitted + $SetupFailed }
    $effectiveActive = if ($null -ne $Active) { @($Active) } else { @(1..$Seconds | ForEach-Object { $Users }) }
    $effectiveLast = if ($LastMs -ge 0) { $LastMs } else { $StartMs + ($effectiveActive.Count * 1000) - 1 }
    $injection = [ordered]@{
        startMs = $StartMs; lastMs = $effectiveLast; entered = $effectiveEntered
        setupFailed = $SetupFailed; submitted = $effectiveSubmitted; active = $effectiveActive
    }
    Set-Content -LiteralPath (Join-Path $dir 'injection.json') -Value ($injection | ConvertTo-Json -Compress -Depth 5) -Encoding ascii
    return $dir
}

function New-GoodLines {
    param([long[]]$DoneMsList = @(100, 200, 300, 400, 500))
    $httpList = @(50, 60, 70, 80, 90)
    $firstList = @(80, 90, 100, 110, 120)
    $lines = @()
    for ($i = 0; $i -lt $DoneMsList.Count; $i++) {
        $lines += New-LedgerLine -TurnId ('g' + $i) -HttpMs $httpList[$i % 5] -FirstTextMs $firstList[$i % 5] -DoneMs $DoneMsList[$i]
    }
    return $lines
}

function New-ScalarInjection {
    param([long]$LastMs, [int]$Entered = 2, [object]$Active = 1)
    return [pscustomobject]@{ startMs = $T0; lastMs = $LastMs; entered = $Entered; active = $Active }
}

try {
    # BP05-A healthy run: counts, window throughput, nearest-rank percentiles, pass verdict
    $goodLines = @(New-GoodLines -DoneMsList @(100, 200, 300, 400, 500))
    $good = New-RunDir -Lines $goodLines -Seconds 60 -Users 5
    $r = Get-BaselineAccounting -RunDir $good -Seconds 60 -Users 5 -KoPercent 0
    Assert-Equal 'BP05-A submitted' 5 $r.submitted
    Assert-Equal 'BP05-A successful' 5 $r.successful
    Assert-Equal 'BP05-A tailCompleted' 0 $r.tailCompleted
    Assert-Equal 'BP05-A windowTps' (5 / 60) $r.windowTps
    Assert-Equal 'BP05-A completionRatio' 1.0 $r.completionRatio
    Assert-True 'BP05-A performancePassed' $r.performancePassed
    Assert-Equal 'BP05-A done p50' 300 $r.percentiles.done.p50
    Assert-Equal 'BP05-A done p95' 500 $r.percentiles.done.p95
    Assert-Equal 'BP05-A done p99' 500 $r.percentiles.done.p99
    Assert-Equal 'BP05-A http p50' 70 $r.percentiles.http.p50
    Assert-Equal 'BP05-A http p95' 90 $r.percentiles.http.p95
    Assert-Equal 'BP05-A firstText p50' 100 $r.percentiles.firstText.p50
    Assert-Equal 'BP05-A firstText p95' 120 $r.percentiles.firstText.p95
    Assert-Equal 'BP05-A others terminalFailed' 0 $r.others.terminalFailed
    Assert-Equal 'BP05-A others timedOut' 0 $r.others.timedOut
    Assert-Equal 'BP05-A others interrupted' 0 $r.others.interrupted
    Assert-Equal 'BP05-A others finalInFlight' 0 $r.others.finalInFlight
    Assert-Equal 'BP05-A windowStartMs' $T0 $r.windowStartMs
    Assert-Equal 'BP05-A windowEndMs' ($T0 + 60000) $r.windowEndMs

    # BP05-B window boundary samples [0, 300000): two in window, two in tail
    $boundaryLines = @(
        (New-LedgerLine -TurnId 'b0' -DoneMs 0),
        (New-LedgerLine -TurnId 'b1' -DoneMs 299999),
        (New-LedgerLine -TurnId 'b2' -DoneMs 300000),
        (New-LedgerLine -TurnId 'b3' -SubmittedMs ($T0 + 1000) -DoneMs 299000)
    )
    $boundary = New-RunDir -Lines $boundaryLines -Seconds 300 -Users 20 -SetupFailed 16 -Entered 21
    $rb = Get-BaselineAccounting -RunDir $boundary -Seconds 300 -Users 20 -KoPercent 0
    Assert-Equal 'BP05-B windowTps' (2 / 300) $rb.windowTps
    Assert-Equal 'BP05-B tailCompleted' 2 $rb.tailCompleted
    Assert-Equal 'BP05-B successful' 4 $rb.successful
    Assert-True 'BP05-B p95 beyond gate keeps performance failed' (-not $rb.performancePassed)

    # BP05-C no successful turns: zero throughput, no percentiles, not passed
    $noneLines = @(
        (New-LedgerLine -TurnId 'c0' -Outcome 'terminalFailed' -Http 'ERROR' -Sse 'TERMINAL' -HasContent $false -HttpMs $null -FirstTextMs $null -DoneMs $null),
        (New-LedgerLine -TurnId 'c1' -Sse 'TIMEOUT' -FirstTextMs $null -DoneMs $null -Outcome 'timedOut'),
        (New-LedgerLine -TurnId 'c2' -Outcome 'interrupted' -Http 'ERROR' -Sse 'NONE' -HasContent $false -HttpMs $null -FirstTextMs $null -DoneMs $null)
    )
    $none = New-RunDir -Lines $noneLines -Seconds 60 -Users 5 -SetupFailed 2
    $rc = Get-BaselineAccounting -RunDir $none -Seconds 60 -Users 5 -KoPercent 0
    Assert-Equal 'BP05-C successful' 0 $rc.successful
    Assert-Equal 'BP05-C submitted' 3 $rc.submitted
    Assert-Equal 'BP05-C windowTps' 0 $rc.windowTps
    Assert-Equal 'BP05-C tailCompleted' 0 $rc.tailCompleted
    Assert-Equal 'BP05-C done percentiles absent' $null $rc.percentiles.done
    Assert-True 'BP05-C performance not passed' (-not $rc.performancePassed)
    Assert-Equal 'BP05-C others terminalFailed' 1 $rc.others.terminalFailed
    Assert-Equal 'BP05-C others timedOut' 1 $rc.others.timedOut
    Assert-Equal 'BP05-C others interrupted' 1 $rc.others.interrupted

    # BP05-D failure denominator: every terminal class counted exactly once
    $mixedLines = @(
        (New-LedgerLine -TurnId 'd0' -DoneMs 100),
        (New-LedgerLine -TurnId 'd1' -Outcome 'terminalFailed' -Http 'ERROR' -Sse 'TERMINAL' -HasContent $false -HttpMs $null -FirstTextMs $null -DoneMs $null),
        (New-LedgerLine -TurnId 'd2' -Outcome 'timedOut' -Sse 'TIMEOUT' -DoneMs $null),
        (New-LedgerLine -TurnId 'd3' -Outcome 'interrupted' -Http 'ERROR' -Sse 'NONE' -HasContent $false -HttpMs $null -FirstTextMs $null -DoneMs $null),
        (New-LedgerLine -TurnId 'd4' -Outcome 'finalInFlight' -HttpMs $null -FirstTextMs $null -DoneMs $null -Sse 'IN_FLIGHT' -HasContent $false)
    )
    $mixed = New-RunDir -Lines $mixedLines -Seconds 60 -Users 5
    $rd = Get-BaselineAccounting -RunDir $mixed -Seconds 60 -Users 5 -KoPercent 0
    Assert-Equal 'BP05-D submitted' 5 $rd.submitted
    Assert-Equal 'BP05-D successful' 1 $rd.successful
    Assert-Equal 'BP05-D others terminalFailed' 1 $rd.others.terminalFailed
    Assert-Equal 'BP05-D others timedOut' 1 $rd.others.timedOut
    Assert-Equal 'BP05-D others interrupted' 1 $rd.others.interrupted
    Assert-Equal 'BP05-D others finalInFlight' 1 $rd.others.finalInFlight
    Assert-Equal 'BP05-D windowTps' (1 / 60) $rd.windowTps
    Assert-True 'BP05-D success ratio below 99 percent fails' (-not $rd.performancePassed)

    # BP05-E success ratio boundary: exactly 99 percent passes, below fails
    $expanded = @()
    for ($i = 0; $i -lt 99; $i++) { $expanded += New-LedgerLine -TurnId ('e' + $i) -DoneMs 100 }
    $expanded += New-LedgerLine -TurnId 'e-bad' -Outcome 'interrupted' -Http 'ERROR' -Sse 'NONE' -HasContent $false -HttpMs $null -FirstTextMs $null -DoneMs $null
    $dirE = New-RunDir -Lines $expanded -Seconds 60 -Users 5
    $resE = Get-BaselineAccounting -RunDir $dirE -Seconds 60 -Users 5 -KoPercent 0
    Assert-Equal 'BP05-E submitted' 100 $resE.submitted
    Assert-True 'BP05-E exactly 99 percent ratio passes' $resE.performancePassed
    $below = @()
    for ($i = 0; $i -lt 89; $i++) { $below += New-LedgerLine -TurnId ('f' + $i) -DoneMs 100 }
    $below += New-LedgerLine -TurnId 'f-bad' -Outcome 'timedOut' -Sse 'TIMEOUT' -DoneMs $null
    $dirF = New-RunDir -Lines $below -Seconds 60 -Users 5
    $resF = Get-BaselineAccounting -RunDir $dirF -Seconds 60 -Users 5 -KoPercent 0
    Assert-True 'BP05-E ratio below 99 percent fails' (-not $resF.performancePassed)

    # BP05-F done P95 boundary: 3000 passes, 3001 fails
    $at3000 = @(New-GoodLines -DoneMsList @(1000, 1000, 1000, 1000, 3000))
    $dirG = New-RunDir -Lines $at3000 -Seconds 60 -Users 5
    $resG = Get-BaselineAccounting -RunDir $dirG -Seconds 60 -Users 5 -KoPercent 0
    Assert-Equal 'BP05-F done p95 exactly 3000' 3000 $resG.percentiles.done.p95
    Assert-True 'BP05-F p95 3000 passes' $resG.performancePassed
    $at3001 = @(New-GoodLines -DoneMsList @(1000, 1000, 1000, 1000, 3001))
    $dirH = New-RunDir -Lines $at3001 -Seconds 60 -Users 5
    $resH = Get-BaselineAccounting -RunDir $dirH -Seconds 60 -Users 5 -KoPercent 0
    Assert-True 'BP05-F p95 3001 fails' (-not $resH.performancePassed)

    # BP05-G KO gate: >= 1 percent fails, below passes; default 0 passes
    $resKo1 = Get-BaselineAccounting -RunDir $good -Seconds 60 -Users 5 -KoPercent 1
    Assert-True 'BP05-G ko percent 1 fails' (-not $resKo1.performancePassed)
    $resKo2 = Get-BaselineAccounting -RunDir $good -Seconds 60 -Users 5 -KoPercent 0.999
    Assert-True 'BP05-G ko percent below 1 passes' $resKo2.performancePassed
    Assert-Equal 'BP05-G ko percent echoed' 0.999 $resKo2.koPercent

    # BP05-H setupFailed passes through for the publication lane
    $dirS = New-RunDir -Lines $goodLines -Seconds 60 -Users 5 -SetupFailed 2 -Entered 9
    $resS = Get-BaselineAccounting -RunDir $dirS -Seconds 60 -Users 5 -KoPercent 0
    Assert-Equal 'BP05-H setupFailed' 2 $resS.setupFailed
    Assert-Equal 'BP05-H entered' 9 $resS.entered
    Assert-True 'BP05-H setup failure keeps accounting valid' $resS.performancePassed

    # BP05-I corruption aborts
    Assert-Throws 'BP05-I missing ledger aborts' {
        $d = New-RunDir -Lines $goodLines
        Remove-Item -LiteralPath (Join-Path $d 'turn-ledger.jsonl') -Force
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 5
    }
    Assert-Throws 'BP05-I missing injection aborts' {
        $d = New-RunDir -Lines $goodLines
        Remove-Item -LiteralPath (Join-Path $d 'injection.json') -Force
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 5
    }
    Assert-Throws 'BP05-I malformed ledger line aborts' {
        $d = New-RunDir -Lines @('{broken json') -Users 1
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 1
    }
    Assert-Throws 'BP05-I unknown outcome aborts' {
        $d = New-RunDir -Lines @(New-LedgerLine -TurnId 'x' -Outcome 'partial') -Users 1
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 1
    }
    Assert-Throws 'BP05-I duplicate turn key aborts' {
        $line = New-LedgerLine -TurnId 'dup'
        $d = New-RunDir -Lines @($line, $line) -Users 2
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 2
    }
    Assert-Throws 'BP05-I injection submitted mismatch aborts' {
        $d = New-RunDir -Lines $goodLines -Submitted 4 -Entered 4 -SetupFailed 0 -Users 1
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 1
    }
    Assert-Throws 'BP05-I entered below submitted plus setupFailed aborts' {
        $d = New-RunDir -Lines $goodLines -Submitted 5 -Entered 4 -SetupFailed 0 -Users 1
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 1
    }
    Assert-Throws 'BP05-I entered below workload width aborts' {
        $d = New-RunDir -Lines @(New-LedgerLine -TurnId 'one') -Users 5 -Entered 4
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 5
    }
    Assert-Throws 'BP05-I injection shorter than window aborts' {
        $d = New-RunDir -Lines @(New-LedgerLine -TurnId 'one') -Seconds 60 -Users 1 -Active @(5, 5)
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 1
    }
    Assert-Throws 'BP05-I injection lost all users aborts' {
        $active = @(1..60 | ForEach-Object { 5 })
        $active[7] = 0
        $d = New-RunDir -Lines @(New-LedgerLine -TurnId 'one') -Seconds 60 -Users 1 -Active $active
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 1
    }
    Assert-Throws 'BP05-I non-integer active cell aborts' {
        $d = New-RunDir -Lines @(New-LedgerLine -TurnId 'one') -Seconds 60 -Users 1 -Active @(1.5)
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 1
    }
    Assert-Throws 'BP05-I success without doneMs aborts' {
        $d = New-RunDir -Lines @(New-LedgerLine -TurnId 'one' -DoneMs $null) -Users 1
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 1
    }
    Assert-Throws 'BP05-I success without content aborts' {
        $d = New-RunDir -Lines @(New-LedgerLine -TurnId 'one' -HasContent $false) -Users 1
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 1
    }
    Assert-Throws 'BP05-I success with non-SUCCESS sse aborts' {
        $d = New-RunDir -Lines @(New-LedgerLine -TurnId 'one' -Sse 'TIMEOUT') -Users 1
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 1
    }
    Assert-Throws 'BP05-I negative relative timing aborts' {
        $d = New-RunDir -Lines @(New-LedgerLine -TurnId 'one' -HttpMs (-5)) -Users 1
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 1
    }
    Assert-Throws 'BP05-I submission before window start aborts' {
        $d = New-RunDir -Lines @(New-LedgerLine -TurnId 'one' -SubmittedMs ($T0 - 1000)) -Users 1
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 1
    }
    Assert-Throws 'BP05-I empty ledger aborts' {
        $d = New-RunDir -Lines @() -Users 1 -Entered 2
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 1
    }
    Assert-Throws 'BP05-I missing username field aborts' {
        $bare = '{"sessionId":"s1","turnId":"t1","submittedMs":' + $T0 + ',"httpMs":50,"firstTextMs":90,"doneMs":200,"http":"OK","sse":"SUCCESS","hasContent":true,"outcome":"successful"}'
        $d = New-RunDir -Lines @($bare) -Users 1
        Get-BaselineAccounting -RunDir $d -Seconds 60 -Users 1
    }
    Assert-Throws 'BP05-I non-positive window aborts' {
        Get-BaselineAccounting -RunDir $good -Seconds 0 -Users 5
    }
    Assert-Throws 'BP05-I ko percent above 100 aborts' {
        Get-BaselineAccounting -RunDir $good -Seconds 60 -Users 5 -KoPercent 101
    }
    Assert-Throws 'BP05-I missing run directory aborts' {
        Get-BaselineAccounting -RunDir (Join-Path $testRoot 'not-there') -Seconds 60 -Users 5
    }

    # BP05-J AC-05 (BP-B03) closed injection-curve enforcement
    Assert-Throws 'BP05-J one-user-per-second curve rejected for 20-user width' {
        $flat = New-RunDir -Lines (New-GoodLines) -Seconds 300 -Users 20 -Active @(1..300 | ForEach-Object { 1 })
        Assert-BaselineInjectionCurve -RunDir (Join-Path $flat 'injection.json') -Users 20 -Seconds 300
    }
    Assert-Throws 'BP05-J overlong curve rejected' {
        $long = New-RunDir -Lines (New-GoodLines) -Seconds 60 -Users 5 -Active @(1..61 | ForEach-Object { 5 })
        Assert-BaselineInjectionCurve -RunDir (Join-Path $long 'injection.json') -Users 5 -Seconds 60
    }
    Assert-NoThrow 'BP05-J exact sustained curve accepted' {
        $ok = New-RunDir -Lines (New-GoodLines) -Seconds 300 -Users 20
        Assert-BaselineInjectionCurve -RunDir (Join-Path $ok 'injection.json') -Users 20 -Seconds 300
    }
    Assert-NoThrow 'BP05-J scheduler tail one second past end accepted' {
        $d = New-RunDir -Lines (New-GoodLines) -Seconds 60 -Users 5 -LastMs ($T0 + 61000)
        Assert-BaselineInjectionCurve -RunDir (Join-Path $d 'injection.json') -Users 5 -Seconds 60
    }
    Assert-Throws 'BP05-J unbounded lastMs past end rejected' {
        $d = New-RunDir -Lines (New-GoodLines) -Seconds 60 -Users 5 -LastMs ($T0 + 61001)
        Assert-BaselineInjectionCurve -RunDir (Join-Path $d 'injection.json') -Users 5 -Seconds 60
    }
    Assert-Throws 'BP05-J sustained injection frozen before final 30s rejected' {
        $d = New-RunDir -Lines (New-GoodLines) -Seconds 60 -Users 5 -LastMs ($T0 + 29999)
        Assert-BaselineInjectionCurve -RunDir (Join-Path $d 'injection.json') -Users 5 -Seconds 60
    }
    Assert-NoThrow 'BP05-J lastMs exactly at final-30s boundary accepted' {
        $d = New-RunDir -Lines (New-GoodLines) -Seconds 60 -Users 5 -LastMs ($T0 + 30000)
        Assert-BaselineInjectionCurve -RunDir (Join-Path $d 'injection.json') -Users 5 -Seconds 60
    }
    Assert-Throws 'BP05-J sustained entered equal to width rejected' {
        $d = New-RunDir -Lines (New-GoodLines) -Seconds 300 -Users 20 -Entered 20
        Assert-BaselineInjectionCurve -RunDir (Join-Path $d 'injection.json') -Users 20 -Seconds 300
    }
    Assert-NoThrow 'BP05-J sustained entered above width accepted' {
        $d = New-RunDir -Lines (New-GoodLines) -Seconds 300 -Users 20 -Entered 21
        Assert-BaselineInjectionCurve -RunDir (Join-Path $d 'injection.json') -Users 20 -Seconds 300
    }
    Assert-NoThrow 'BP05-J unwrapped scalar active accepted for smoke curve' {
        Assert-BaselineInjectionCurve -Injection (New-ScalarInjection -LastMs ($T0 + 999) -Entered 1 -Active 1) -Users 1 -Seconds 1
    }
    Assert-Throws 'BP05-J scalar active rejected for sustained width' {
        Assert-BaselineInjectionCurve -Injection (New-ScalarInjection -LastMs ($T0 + 59999)) -Users 20 -Seconds 60
    }
    Assert-Throws 'BP05-J missing injection file aborts curve assert' {
        Assert-BaselineInjectionCurve -RunDir (Join-Path $testRoot 'no-such-run') -Users 20 -Seconds 300
    }
    # Smoke: 1 user, 1 second, single turn, entered == Users, scalar array round-trip
    $smokeLines = @(New-LedgerLine -TurnId 'smoke-1' -DoneMs 200)
    $smoke = New-RunDir -Lines $smokeLines -Seconds 1 -Users 1 -Sustained $false
    $rs = Get-BaselineAccounting -RunDir $smoke -Seconds 1 -Users 1 -KoPercent 0
    Assert-Equal 'BP05-J smoke submitted' 1 $rs.submitted
    Assert-Equal 'BP05-J smoke successful' 1 $rs.successful
    Assert-Equal 'BP05-J smoke entered equals width' 1 $rs.entered
    Assert-True 'BP05-J smoke single-turn passes' $rs.performancePassed
    Assert-NoThrow 'BP05-J smoke curve accepted' {
        Assert-BaselineInjectionCurve -RunDir (Join-Path $smoke 'injection.json') -Users 1 -Seconds 1
    }
    Assert-Throws 'BP05-J smoke wrong peak cell rejected' {
        $d = New-RunDir -Lines $smokeLines -Seconds 1 -Users 1 -Sustained $false -Active @(2)
        Assert-BaselineInjectionCurve -RunDir (Join-Path $d 'injection.json') -Users 1 -Seconds 1
    }
    Assert-Throws 'BP05-J accounting aborts on flat one-user curve for 20 users' {
        $d = New-RunDir -Lines (New-GoodLines) -Seconds 300 -Users 20 -Active @(1..300 | ForEach-Object { 1 })
        Get-BaselineAccounting -RunDir $d -Seconds 300 -Users 20
    }
} finally {
    Remove-Item -LiteralPath $testRoot -Recurse -Force -ErrorAction SilentlyContinue
}

foreach ($failure in $failures) { Write-Output ('FAIL ' + $failure) }
Write-Output ('BP-05 accounting checks passed: ' + $pass + ', failed: ' + $failures.Count)
if ($failures.Count -gt 0) { throw 'Baseline accounting checks failed.' }
