# Hard stress test of the launcher's eye-first pipe (EyeCmdPipeClient). Windows only: the launcher is a Windows exe.
# Prints one table per case, "CASE name PASS|RED detail" lines and "RESULT n/N". Any lost/garbled reply or hang is RED.
param([Parameter(Mandatory)][string]$Launcher, [int]$Seq = 500, [int]$Trials = 10)
$ErrorActionPreference = 'Continue'
. "$PSScriptRoot/eye-pipe-lib.ps1"
$lib = (Resolve-Path "$PSScriptRoot/eye-pipe-lib.ps1").Path
$w = (Resolve-Path $Launcher).Path
$script:tot = 0; $script:ok = 0
function Chk([string]$name, [bool]$cond, [string]$detail = '') {
    $script:tot++; if ($cond) { $script:ok++; Write-Host "CASE $name PASS $detail" } else { Write-Host "CASE $name RED $detail" }
}
function Budget([string]$name, [System.Diagnostics.Stopwatch]$sw) {
    $s = [int]$sw.Elapsed.TotalSeconds; Write-Host "STEP $name took $s s"; if ($s -gt 180) { Write-Host "BUDGET $name took $s s (over 3 min)" }
}
function Eye { Get-CimInstance Win32_Process -Filter "Name='wkappbot-core.exe'" | Where-Object { $_.CommandLine -match '\seye\s*("|$)' } | ForEach-Object { [int]$_.ProcessId } }
function Kill-Cores { Get-Process -Name wkappbot-core -ErrorAction SilentlyContinue | Stop-Process -Force; Start-Sleep -Milliseconds 500 }
function Start-Eye {
    $o = "$env:RUNNER_TEMP\eye.out.txt"; $e = "$env:RUNNER_TEMP\eye.err.txt"
    Start-Process -FilePath $w -ArgumentList 'eye' -WindowStyle Hidden -RedirectStandardOutput $o -RedirectStandardError $e | Out-Null
    for ($i = 0; $i -lt 60; $i++) { Start-Sleep -Seconds 1; if ([System.IO.Directory]::GetFiles('\\.\pipe\') -match 'WKAppBotCmdPipe') { return $i } }
    return -1
}
function Row([string]$label, $v) {
    '| {0} | {1} | {2} | {3} | {4} |' -f $label, (Get-Pct $v 0.5), (Get-Pct $v 0.95), (Get-Pct $v 0.99), (Get-Pct $v 1.0)
}

# reference reply: the direct (--only-core) answer of the cheap command
Kill-Cores
$ref = Invoke-L $w @('version', '--only-core')
$refHash = Get-ReplyHash $ref.bytes
$refText = Get-ReplyText $ref.bytes
Write-Host ("REFERENCE reply ({0} chars): {1}" -f $refText.Length, $refText.Substring(0, [Math]::Min(160, $refText.Length)))
Chk 'reference-direct-reply' ($ref.rc -eq 0 -and $ref.bytes.Length -gt 0) "rc=$($ref.rc) bytes=$($ref.bytes.Length) ms=$([int]$ref.ms)"
$up = Start-Eye
Chk 'eye-starts' ($up -ge 0) "pipe up after $up s"
1..5 | ForEach-Object { $null = Invoke-L $w @('version') }

# 1. warm latency: Seq sequential pipe calls vs Seq direct calls
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$pm = @(); $dm = @(); $served = 0; $bad = 0; $hang = 0
1..$Seq | ForEach-Object {
    $r = Invoke-L $w @('version'); $pm += $r.ms; if ($r.route -eq 'eye') { $served++ }
    if ($r.hang) { $hang++ } elseif ((Get-ReplyHash $r.bytes) -ne $refHash) { $bad++; if ($bad -eq 1) { $t = Get-ReplyText $r.bytes; Write-Host ("FIRST MISMATCH via {0} ({1} chars): {2}" -f $r.route, $t.Length, $t.Substring(0, [Math]::Min(160, $t.Length))) } }
}
Budget 'warm pipe calls' $sw; $sw.Restart()
1..$Seq | ForEach-Object {
    $r = Invoke-L $w @('version', '--only-core'); $dm += $r.ms
    if ($r.hang) { $hang++ } elseif ((Get-ReplyHash $r.bytes) -ne $refHash) { $bad++ }
}
Budget 'warm direct calls' $sw
Write-Host "TABLE 1 warm latency, $Seq sequential calls each (ms)"; Write-Host '| path | p50 | p95 | p99 | max |'; Write-Host '|---|---|---|---|---|'
Write-Host (Row 'pipe (eye first)' $pm); Write-Host (Row 'direct (--only-core)' $dm)
$rate = [Math]::Round(100.0 * $served / $Seq, 1)
Write-Host "pipe hit rate: $served/$Seq ($rate %)"
Chk 'warm-replies-identical' ($bad -eq 0 -and $hang -eq 0) "garbled=$bad hang=$hang"
Chk 'warm-hit-rate' ($rate -ge 95) "hit=$rate % (needs >= 95)"

# 2. concurrency
foreach ($n in 8, 32) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $res = 1..$n | ForEach-Object -ThrottleLimit $n -Parallel {
        . $using:lib
        $m = @(); $lost = 0; $garbled = 0; $eye = 0
        1..100 | ForEach-Object {
            $r = Invoke-L $using:w @('version'); $m += $r.ms
            if ($r.hang -or $r.rc -ne 0 -or $r.bytes.Length -eq 0) { $lost++ } elseif ((Get-ReplyHash $r.bytes) -ne $using:refHash) { $garbled++ }
            if ($r.route -eq 'eye') { $eye++ }
        }
        [pscustomobject]@{ ms = $m; lost = $lost; garbled = $garbled; eye = $eye }
    }
    Budget "concurrency x$n" $sw
    $all = @($res | ForEach-Object { $_.ms }); $lost = ($res | Measure-Object lost -Sum).Sum; $gar = ($res | Measure-Object garbled -Sum).Sum; $e = ($res | Measure-Object eye -Sum).Sum
    Write-Host "TABLE 2 concurrency $n clients x 100 calls (ms)"; Write-Host '| clients | p50 | p95 | p99 | max |'; Write-Host '|---|---|---|---|---|'; Write-Host (Row "$n" $all)
    Write-Host "pipe-served $e/$($n * 100)"
    Chk "concurrency-$n-no-lost-no-garbled" ($lost -eq 0 -and $gar -eq 0) "lost=$lost garbled=$gar"
}

# 3. cold start: no eye running, consecutive calls until one is served by the eye (max 3 tries)
$sw = [System.Diagnostics.Stopwatch]::StartNew(); $first = @(); $hits = @(); $coldBad = 0
1..$Trials | ForEach-Object {
    Kill-Cores; $hit = 'none'
    for ($t = 1; $t -le 3; $t++) {
        $r = Invoke-L $w @('version'); if ($t -eq 1) { $first += $r.ms }
        if ($r.hang -or (Get-ReplyHash $r.bytes) -ne $refHash) { $coldBad++ }
        if ($r.route -eq 'eye' -and $hit -eq 'none') { $hit = "try$t" }
    }
    $hits += $hit
}
Budget 'cold start trials' $sw
Write-Host "TABLE 3 cold start, $Trials trials (first call = eye absent)"; Write-Host '| metric | value |'; Write-Host '|---|---|'
Write-Host ("| time to first reply p50 / max ms | {0} / {1} |" -f (Get-Pct $first 0.5), (Get-Pct $first 1.0))
Write-Host ("| served by the eye on | {0} |" -f (($hits | Group-Object | ForEach-Object { "$($_.Name) x$($_.Count)" }) -join ', '))
Chk 'cold-replies-correct' ($coldBad -eq 0) "garbled/hung=$coldBad"

# 4. crash recovery: kill the eye while 4 clients are mid-burst; every reply must still be correct
Kill-Cores; $null = Start-Eye; 1..3 | ForEach-Object { $null = Invoke-L $w @('version') }
$job = 1..4 | ForEach-Object -ThrottleLimit 4 -AsJob -Parallel {
    . $using:lib
    $fail = 0
    1..100 | ForEach-Object { $r = Invoke-L $using:w @('version'); if ($r.hang -or $r.rc -ne 0 -or (Get-ReplyHash $r.bytes) -ne $using:refHash) { $fail++ } }
    $fail
}
Start-Sleep -Milliseconds 1500
$victim = @(Eye); $victim | ForEach-Object { Stop-Process -Id $_ -Force -ErrorAction SilentlyContinue }
Write-Host "killed eye pid(s): $($victim -join ',')"
$fails = ($job | Receive-Job -Wait -AutoRemoveJob | Measure-Object -Sum).Sum
Chk 'crash-burst-zero-failures' ($fails -eq 0 -and $victim.Count -gt 0) "failures=$fails (eye killed: $($victim.Count -gt 0))"
$back = $false; $sw = [System.Diagnostics.Stopwatch]::StartNew()
while ($sw.Elapsed.TotalSeconds -lt 60 -and -not $back) { $r = Invoke-L $w @('version'); if (@(Eye).Count -gt 0 -and $r.route -eq 'eye') { $back = $true } else { Start-Sleep -Seconds 2 } }
Chk 'crash-eye-comes-back' $back "after $([int]$sw.Elapsed.TotalSeconds) s"

# 5. large payload and Korean argument, byte-identical between the pipe and the direct run
$dir = Join-Path $env:RUNNER_TEMP 'pipe-stress'; New-Item -ItemType Directory -Force $dir | Out-Null
$big = Join-Path $dir 'big.txt'
$sb = [System.Text.StringBuilder]::new(); 1..30000 | ForEach-Object { [void]$sb.AppendLine("line $_ " + ('x' * 60) + ' 한글') }
[System.IO.File]::WriteAllText($big, $sb.ToString(), [System.Text.UTF8Encoding]::new($false))
$d1 = Invoke-L $w @('file', 'read', $big, '--limit', '100000', '--budget', '4000000', '--only-core') 120000
$p1 = Invoke-L $w @('file', 'read', $big, '--limit', '100000', '--budget', '4000000') 120000
Write-Host ("large reply: direct {0} bytes (rc {1}), pipe {2} bytes (rc {3}, route {4})" -f $d1.bytes.Length, $d1.rc, $p1.bytes.Length, $p1.rc, $p1.route)
Chk 'large-reply-over-1MB' ($d1.bytes.Length -gt 1MB -and $p1.bytes.Length -gt 1MB) "direct=$($d1.bytes.Length) pipe=$($p1.bytes.Length)"
Chk 'large-reply-identical' ((Get-ReplyHash $d1.bytes) -eq (Get-ReplyHash $p1.bytes) -and -not $p1.hang) "route=$($p1.route)"
$ko = Join-Path $dir '한글-경로-테스트.txt'
[System.IO.File]::WriteAllText($ko, "안녕하세요 대변인 좌석 1211`n거절을 지우는 법", [System.Text.UTF8Encoding]::new($false))
$d2 = Invoke-L $w @('file', 'read', $ko, '--only-core'); $p2 = Invoke-L $w @('file', 'read', $ko)
$txt = [System.Text.Encoding]::UTF8.GetString($p2.bytes)
Chk 'korean-roundtrip-identical' ((Get-ReplyHash $d2.bytes) -eq (Get-ReplyHash $p2.bytes) -and $txt.Contains('안녕하세요 대변인 좌석 1211') -and $txt.Contains('거절을 지우는 법')) "route=$($p2.route) bytes=$($p2.bytes.Length)"

# 6. stale pipe: a server owns the pipe name but never answers; the launcher must return, not hang
Kill-Cores
$srv = Start-Job { $s = [System.IO.Pipes.NamedPipeServerStream]::new('WKAppBotCmdPipe', 'InOut', 4, 'Byte', 'Asynchronous'); while ($true) { $s.WaitForConnection(); Start-Sleep -Seconds 120 } }
Start-Sleep -Seconds 2
$bound = @(); $staleBad = 0; $staleHang = 0
1..3 | ForEach-Object {
    $r = Invoke-L $w @('version') 30000; $bound += $r.ms; Write-Host ("stale pipe call: {0} ms, trace: {1}" -f [int]$r.ms, $r.trace)
    if ($r.hang) { $staleHang++ } elseif ((Get-ReplyHash $r.bytes) -ne $refHash) { $staleBad++ }
}
Stop-Job $srv -ErrorAction SilentlyContinue; Remove-Job $srv -Force -ErrorAction SilentlyContinue
Write-Host ("stale pipe per-call ms: " + (($bound | ForEach-Object { [int]$_ }) -join ', '))
Write-Host "TABLE 6 stale pipe (a server holds the name and never answers): 3 calls, ms max=$([int](Get-Pct $bound 1.0)), bound waited=30000 ms"
Chk 'stale-pipe-no-hang' ($staleHang -eq 0 -and $staleBad -eq 0 -and (Get-Pct $bound 1.0) -lt 10000) "hang=$staleHang garbled=$staleBad max=$([int](Get-Pct $bound 1.0)) ms (must be < 10000)"

Kill-Cores
Write-Host "RESULT $script:ok/$script:tot windows-latest"
exit ($script:tot - $script:ok)
