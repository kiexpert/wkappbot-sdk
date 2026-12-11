# Per-spawn wall and CPU cost on this Windows runner (Defender is the only AV here; the owner's PC runs more security modules).
# Cold = a never-run copy of the exe (first launch is scanned), warm = the same exe again, eye = `wkappbot version` answered by the running eye.
param([string]$Bin = "$PWD\bin", [int]$N = 20)
$ErrorActionPreference = 'Continue'
function Pct($a, $p) { $s = $a | Sort-Object; $s[[Math]::Min($s.Count - 1, [int][Math]::Ceiling($p / 100 * $s.Count) - 1)] }
function Spawn([string]$exe, [string[]]$arg) {
  $sw = [Diagnostics.Stopwatch]::StartNew()
  $p = Start-Process -FilePath $exe -ArgumentList $arg -NoNewWindow -PassThru -RedirectStandardOutput "$env:RUNNER_TEMP\o.txt" -RedirectStandardError "$env:RUNNER_TEMP\e.txt"
  $p.WaitForExit(); $sw.Stop()
  [pscustomobject]@{ wall = $sw.Elapsed.TotalMilliseconds; cpu = $p.TotalProcessorTime.TotalMilliseconds }
}
function Row([string]$name, $runs) {
  $w = $runs.wall; $c = $runs.cpu
  "BENCH {0,-26} n={1} wall ms median={2:N0} p90={3:N0}   cpu ms median={4:N0} p90={5:N0}" -f $name, $runs.Count, (Pct $w 50), (Pct $w 90), (Pct $c 50), (Pct $c 90)
}
$core = Join-Path $Bin 'wkappbot-core.exe'; $launcher = Join-Path $Bin 'wkappbot.exe'
# cold: a fresh copy each run (new file = a new scan)
$cold = 1..$N | ForEach-Object { $c = Join-Path $env:RUNNER_TEMP "cold$_.exe"; Copy-Item $core $c; Spawn $c @('version') }
Row 'core cold (fresh copy)' $cold
$null = Spawn $core @('version')
$warm = 1..$N | ForEach-Object { Spawn $core @('version') }
Row 'core warm (same exe)' $warm
$git = (Get-Command git.exe).Source
$g = 1..$N | ForEach-Object { Spawn $git @('--version') }; Row 'git.exe --version' $g
$rg = (Get-Command rg.exe -ErrorAction SilentlyContinue).Source
if ($rg) { $r = 1..$N | ForEach-Object { Spawn $rg @('--version') }; Row 'rg.exe --version' $r } else { "BENCH rg.exe not installed" }
$cmd = 1..$N | ForEach-Object { Spawn "$env:SystemRoot\System32\cmd.exe" @('/c', 'exit') }; Row 'cmd.exe /c exit (floor)' $cmd
# eye answered: the launcher still spawns (one exe), the core does not
Start-Process -FilePath $launcher -ArgumentList 'eye' -WindowStyle Hidden -RedirectStandardOutput "$env:RUNNER_TEMP\eye.o" -RedirectStandardError "$env:RUNNER_TEMP\eye.e"
for ($i = 0; $i -lt 40; $i++) { Start-Sleep 1; if ([IO.Directory]::GetFiles('\\.\pipe\') -match 'WKAppBotCmdPipe') { break } }
1..3 | ForEach-Object { $null = Spawn $launcher @('version') }
$before = (Get-Process -Name wkappbot-core -ErrorAction SilentlyContinue | Measure-Object).Count
$env:WKAPPBOT_PIPE_TRACE = '1'
$eye = 1..$N | ForEach-Object { Spawn $launcher @('version') }
$after = (Get-Process -Name wkappbot-core -ErrorAction SilentlyContinue | Measure-Object).Count
Row 'launcher -> eye (version)' $eye
"BENCH core processes before/after the $N eye-answered calls: $before / $after (CPU above is the launcher's only; the eye's own CPU is not in it)"
