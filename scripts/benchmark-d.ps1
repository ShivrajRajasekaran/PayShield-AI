<#
.SYNOPSIS
  §18 comparison D: reconciliation enabled vs disabled on the SAME fault schedule, against the real app and simulator jars.

.DESCRIPTION
  For each mode (on, off) this starts a fresh simulator and the app (PAYSHIELD_RECONCILIATION_ENABLED=true|false) against the
  Compose PostgreSQL, then drives the identical schedule through the real HTTP API as the demo customer: every simulator
  magic-amount scenario (paise .00 to .11) x -Repetitions. It never calls "Check status", so a recovery can only come from
  webhooks or reconciliation. It records each payment's final state and time to its correct state, reads credits, reversals
  and initiations from PostgreSQL, counts the payments the simulator recorded from its own log, writes
  docs/eval/comparison-d.json and renders it with `ml-training comparison-d`.
  Secrets come from scripts/dev-env.ps1 (.env) and are never printed.

.EXAMPLE
  .\scripts\benchmark-d.ps1                    # build jars, run both modes (about 12 minutes), update docs/evaluation-results.md
  .\scripts\benchmark-d.ps1 -SkipBuild -Repetitions 3 -WindowSeconds 180
#>
param(
  [int]$Repetitions = 10,
  [int]$WindowSeconds = 240,
  [switch]$SkipBuild
)
$ErrorActionPreference = 'Stop'
Set-Location (Split-Path $PSScriptRoot -Parent)
. "$PSScriptRoot\dev-env.ps1"
$java = 'C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot\bin\java.exe'
$base = 'http://localhost:8080'
$db = 'payshield_bench_d'                     # a fresh database per mode: both start from the identical, empty state
$logs = Join-Path $env:TEMP 'payshield-bench-d'
New-Item -ItemType Directory -Force $logs, 'docs\eval' | Out-Null

if (-not $SkipBuild) { & .\mvnw.cmd -B -ntp -q -DskipTests package; if ($LASTEXITCODE -ne 0) { throw 'build failed' } }
cmd /c "docker compose up -d postgres >nul 2>&1"

$scenarios = 'HEALTHY','CALLBACK_LOST','CALLBACK_DUPLICATE','CALLBACK_OUT_OF_ORDER','PENDING_LONG','TIMEOUT_AFTER_ACCEPT',
             'TIMEOUT_BEFORE_ACCEPT','FINAL_FAILURE','SUCCESS_THEN_REVERSAL','REFUND_AFTER_SUCCESS','AMOUNT_MISMATCH','BAD_SIGNATURE'
$expected = @{ FINAL_FAILURE = 'FAILED'; SUCCESS_THEN_REVERSAL = 'REVERSED'; REFUND_AFTER_SUCCESS = 'REFUNDED'; AMOUNT_MISMATCH = 'UNDER_REVIEW' }

# PS 5.1 turns any native stderr line (even a harmless NOTICE) into a terminating error under 'Stop': relax it locally
function Sql([string]$q, [string]$database = $db) {
  $ErrorActionPreference = 'Continue'
  docker compose exec -T postgres psql -U payshield -d $database -tA -F '|' -v ON_ERROR_STOP=1 -c $q 2>$null
  if ($LASTEXITCODE -ne 0) { throw "SQL failed (exit $LASTEXITCODE): $($q.Substring(0, [Math]::Min(60, $q.Length)))" }
}
function Wait-Up([string]$url) {
  $deadline = (Get-Date).AddSeconds(120)
  while ((Get-Date) -lt $deadline) {
    try { if ((Invoke-RestMethod $url -TimeoutSec 2).status -eq 'UP') { return } } catch { }
    Start-Sleep -Milliseconds 500
  }
  throw "not up: $url"
}

function Run-Mode([string]$mode) {
  $env:PAYSHIELD_RECONCILIATION_ENABLED = $(if ($mode -eq 'on') { 'true' } else { 'false' })
  $null = Sql "drop database if exists $db with (force)" 'payshield'
  $null = Sql "create database $db" 'payshield'
  $simLog = Join-Path $logs "sim-$mode.log"
  $sim = Start-Process $java -ArgumentList '-jar','simulator\target\simulator-0.1.0-SNAPSHOT-exec.jar','--sim.seed=42' `
           -RedirectStandardOutput $simLog -RedirectStandardError "$simLog.err" -PassThru -WindowStyle Hidden
  $app = Start-Process $java -ArgumentList '-jar','app\target\app-0.1.0-SNAPSHOT.jar','--spring.profiles.active=demo',"--spring.datasource.url=jdbc:postgresql://localhost:5432/$db" `
           -RedirectStandardOutput (Join-Path $logs "app-$mode.log") -RedirectStandardError (Join-Path $logs "app-$mode.err") -PassThru -WindowStyle Hidden
  try {
    Wait-Up 'http://localhost:8090/actuator/health'; Wait-Up "$base/actuator/health"
    Start-Sleep -Seconds 12                                                    # let the health probes fill their windows
    $s = New-Object Microsoft.PowerShell.Commands.WebRequestSession
    $login = Invoke-WebRequest "$base/login" -WebSession $s -UseBasicParsing
    $csrf = ([regex]'name="_csrf" value="([^"]+)"').Match($login.Content).Groups[1].Value
    $null = Invoke-WebRequest "$base/login" -Method Post -WebSession $s -UseBasicParsing -MaximumRedirection 5 `
              -Body @{ username = 'customer@payshield.test'; password = $env:PAYSHIELD_DEMO_CUSTOMER_PASSWORD; _csrf = $csrf }
    $page = Invoke-WebRequest "$base/wallet" -WebSession $s -UseBasicParsing
    $token = ([regex]'name="_csrf" content="([^"]+)"').Match($page.Content).Groups[1].Value
    $header = ([regex]'name="_csrf_header" content="([^"]+)"').Match($page.Content).Groups[1].Value
    function Post([string]$path, $body) {
      Invoke-RestMethod "$base$path" -Method Post -WebSession $s -ContentType 'application/json' -TimeoutSec 30 `
        -Headers @{ $header = $token; 'Idempotency-Key' = [guid]::NewGuid().ToString() } -Body ($body | ConvertTo-Json -Compress -Depth 5)
    }

    # the identical schedule in both modes: repetition r uses rupees 500+r, scenario = paise % 100
    $runs = New-Object System.Collections.Generic.List[object]
    for ($r = 1; $r -le $Repetitions; $r++) {
      for ($k = 0; $k -lt $scenarios.Count; $k++) {
        $paise = [long](500 + $r) * 100 + $k
        $intent = Post '/api/v1/topups' @{ amountPaise = $paise; currency = 'INR' }
        $null = Post "/api/v1/topups/$($intent.id)/risk" @{ clientProbe = @{ samplesMs = @(40, 45, 50); failures = 0; attempts = 3 } }
        $paid = $true
        try { $null = Post "/api/v1/topups/$($intent.id)/pay" @{ acknowledgeRisk = $true } } catch { $paid = $false }   # e.g. 409 HARD_OUTAGE
        $exp = $expected[$scenarios[$k]]; if (-not $exp) { $exp = 'COMPLETED' }
        $runs.Add([pscustomobject]@{ scenario = $scenarios[$k]; paise = $paise; expected = $exp; id = $intent.id; paidAt = Get-Date
                                     final = $(if ($paid) { $null } else { 'NOT_PAID' }); seconds = $null; paid = $paid })
      }
    }
    Write-Host "[$mode] $($runs.Count) payments started; watching for up to $WindowSeconds s each"

    while ($true) {
      $open = @($runs | Where-Object { $_.paid -and $null -eq $_.seconds -and ((Get-Date) - $_.paidAt).TotalSeconds -lt $WindowSeconds })
      if ($open.Count -eq 0) { break }
      foreach ($run in $open) {
        $run.final = (Invoke-RestMethod "$base/api/v1/topups/$($run.id)" -WebSession $s -TimeoutSec 10).view
        if ($run.final -eq $run.expected) { $run.seconds = [int][math]::Ceiling(((Get-Date) - $run.paidAt).TotalSeconds) }
      }
      Start-Sleep -Seconds 2
    }
    foreach ($run in $runs | Where-Object { $_.paid -and $null -eq $_.seconds }) { $run.final = (Invoke-RestMethod "$base/api/v1/topups/$($run.id)" -WebSession $s).view }

    # facts from the database, one query per mode. Timing is SERVER-side (audit timestamps, ms): from the attempt's creation to
    # the event that produced the expected state, so the client's polling cadence plays no part in it.
    $ids = ($runs | ForEach-Object { "'$($_.id)'" }) -join ','
    $facts = @{}
    Sql @"
with t as (
  select a.id as attempt, i.id as intent,
         min(x.occurred_at) filter (where x.action = 'ATTEMPT_CREATED') as created,
         min(x.occurred_at) filter (where x.action = 'WALLET_CREDITED') as completed,
         min(x.occurred_at) filter (where x.action = 'PROVIDER_STATUS_FAILED') as failed,
         min(x.occurred_at) filter (where x.action = 'RECOVERY_REVERSED') as reversed,
         min(x.occurred_at) filter (where x.action = 'RECOVERY_REFUNDED') as refunded,
         min(x.occurred_at) filter (where x.action in ('PROVIDER_DATA_MISMATCH', 'PROVIDER_STATUS_CONFLICT', 'PROVIDER_REFERENCE_CONFLICT',
                                                      'INITIATION_ACCEPTED_AFTER_FAILED', 'REVERSAL_EXCEEDS_BALANCE')) as escalated,
         count(*) filter (where x.action in ('ATTEMPT_CREATED', 'INITIATION_RESENT')) as sends
    from topup_intents i join payment_attempts a on a.intent_id = i.id
    left join audit_events x on x.entity_type = 'payment_attempt' and x.entity_id = a.id
   where i.id in ($ids) group by a.id, i.id)
select t.intent, t.attempt,
       (select count(*) from wallet_entries e where e.attempt_id = t.attempt and e.entry_type = 'CREDIT'),
       (select count(*) from wallet_entries e where e.attempt_id = t.attempt and e.entry_type = 'REVERSAL'),
       t.sends,
       coalesce(round(extract(epoch from t.completed - t.created) * 1000)::text, ''),
       coalesce(round(extract(epoch from t.failed - t.created) * 1000)::text, ''),
       coalesce(round(extract(epoch from t.reversed - t.created) * 1000)::text, ''),
       coalesce(round(extract(epoch from t.refunded - t.created) * 1000)::text, ''),
       coalesce(round(extract(epoch from t.escalated - t.created) * 1000)::text, '')
  from t
"@ | ForEach-Object { $c = $_ -split '\|'; if ($c.Count -ge 10) { $facts[$c[0]] = $c } }
    $column = @{ COMPLETED = 5; FAILED = 6; REVERSED = 7; REFUNDED = 8; UNDER_REVIEW = 9 }
    $dup = [int](Sql "select count(*) from (select e.attempt_id from wallet_entries e join payment_attempts a on a.id = e.attempt_id where a.intent_id in ($ids) and e.entry_type = 'CREDIT' group by e.attempt_id having count(*) > 1) d")
    $simText = Get-Content $simLog -Raw

    $payments = foreach ($run in $runs) {
      $f = $facts[$run.id]
      $attempt = if ($f) { $f[1] } else { $null }
      $ms = if ($f -and $f[$column[$run.expected]] -ne '') { [long]$f[$column[$run.expected]] } else { $null }
      $inWindow = $null -ne $ms -and $ms -le $WindowSeconds * 1000 -and $run.final -eq $run.expected
      [pscustomobject]@{
        scenario = $run.scenario; paise = $run.paise; expected = $run.expected
        final = $(if ($inWindow -or $run.final -ne $run.expected) { $run.final } else { 'LATE:' + $run.final }); millis = $(if ($inWindow) { $ms } else { $null })
        credits = if ($f) { [int]$f[2] } else { 0 }; reversals = if ($f) { [int]$f[3] } else { 0 }; initiations = if ($f) { [int]$f[4] } else { 0 }
        providerCreates = if ($attempt) { ([regex]::Matches($simText, "payment created merchantRef=$attempt ")).Count } else { 0 }
      }
    }
    $ok = @($payments | Where-Object { $_.final -eq $_.expected }).Count
    Write-Host "[$mode] correct: $ok/$($payments.Count); duplicate credits: $dup"
    return [pscustomobject]@{ duplicateCredits = $dup; payments = @($payments) }
  } finally {
    Stop-Process -Id $app.Id -Force -ErrorAction SilentlyContinue
    Stop-Process -Id $sim.Id -Force -ErrorAction SilentlyContinue
    Remove-Item Env:PAYSHIELD_RECONCILIATION_ENABLED -ErrorAction SilentlyContinue
    Start-Sleep -Seconds 2
  }
}

$result = [ordered]@{
  generatedAt = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ'); repetitions = $Repetitions; windowSeconds = $WindowSeconds
  simulatorSeed = 42; delayScale = 1.0; modes = [ordered]@{ on = (Run-Mode 'on'); off = (Run-Mode 'off') }
}
$json = $result | ConvertTo-Json -Depth 6
[IO.File]::WriteAllText((Resolve-Path 'docs\eval').Path + '\comparison-d.json', $json, (New-Object Text.UTF8Encoding($false)))
& $java -jar ml-training\target\ml-training-0.1.0-SNAPSHOT.jar comparison-d --input=docs/eval/comparison-d.json --report=docs/evaluation-results.md
if ($LASTEXITCODE -ne 0) { throw 'rendering failed' }
