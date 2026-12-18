# Launcher startup measurement (windows-latest). Usage: launcher-startup.ps1 -Root <dir holding variants/<name>/{wkappbot.exe,wkappbot-core.exe}> -Repo <a git checkout> [-Calls 40]
# Per variant, eye UP: image size, ms/call (median and mean of N calls of `wkappbot git rev-parse HEAD`, one shell, wall clock), 32-way p50 (32 callers x 8 calls),
# and ONE ETW-traced call: processes created, image-load count, mapped MB, and the distinct image names loaded (names only, no runner paths).
param([Parameter(Mandatory)][string]$Root, [Parameter(Mandatory)][string]$Repo, [int]$Calls = 40, [string]$Out = 'startup.md')
$ErrorActionPreference = 'Continue'; $ProgressPreference = 'SilentlyContinue'
$git = (Get-Command git.exe).Source
function Get-Data($e, $name) { $d = $e.EventData.Data | Where-Object { $_.Name -eq $name } | Select-Object -First 1; if ($d) { if ($d.'#text') { $d.'#text' } else { "$d" } } }
function Run-Call($exe, $argv) { $psi = [Diagnostics.ProcessStartInfo]::new($exe); $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true; $psi.UseShellExecute = $false; $psi.WorkingDirectory = $Repo
  foreach ($a in $argv) { [void]$psi.ArgumentList.Add($a) }; $p = [Diagnostics.Process]::Start($psi); $e = $p.StandardError.ReadToEndAsync(); $o = $p.StandardOutput.ReadToEnd(); $p.WaitForExit(); $o.Trim() }
function Ms-List($exe, $argv, $n) { Run-Call $exe $argv | Out-Null; $l = @(); for ($i = 0; $i -lt $n; $i++) { $sw = [Diagnostics.Stopwatch]::StartNew(); Run-Call $exe $argv | Out-Null; $l += $sw.Elapsed.TotalMilliseconds }; $l | Sort-Object }
function Trace-Names($exe, $argv) {
  $etl = Join-Path $env:RUNNER_TEMP 'wkstart.etl'; $xmlf = Join-Path $env:RUNNER_TEMP 'wkstart.xml'
  try {
    logman stop wkstart -ets *> $null; Remove-Item $etl, $xmlf -ErrorAction SilentlyContinue
    logman create trace wkstart -ets -o $etl -p 'Microsoft-Windows-Kernel-Process' 0x50 0xff -bs 1024 -nb 16 256 *> $null
    $p = Start-Process -FilePath $exe -ArgumentList $argv -PassThru -Wait -NoNewWindow -WorkingDirectory $Repo -RedirectStandardOutput (Join-Path $env:RUNNER_TEMP 'so.txt') -RedirectStandardError (Join-Path $env:RUNNER_TEMP 'se.txt')
    Start-Sleep -Milliseconds 300; logman stop wkstart -ets *> $null; tracerpt $etl -of XML -o $xmlf -y *> $null; [xml]$x = Get-Content $xmlf -Raw
    $loads = @($x.Events.Event | Where-Object { ("$($_.System.EventID.'#text')" -eq '5' -or "$($_.System.EventID)" -eq '5') -and (Get-Data $_ 'ImageName') })
    $mine = @($loads | Where-Object { $pv = Get-Data $_ 'ProcessID'; if (-not $pv) { $pv = $_.System.Execution.ProcessID }; [int]$pv -eq $p.Id })
    $bytes = 0L; $names = foreach ($e in $mine) { $bytes += [int64](Get-Data $e 'ImageSize'); Split-Path (Get-Data $e 'ImageName') -Leaf }
    return @{ loads = $mine.Count; mb = [math]::Round($bytes / 1MB, 1); names = (($names | Group-Object | ForEach-Object { if ($_.Count -gt 1) { "$($_.Name) x$($_.Count)" } else { $_.Name } }) -join ', ') }
  } catch { return @{ loads = 'n/a'; mb = 'n/a'; names = "ETW failed: $_" } }
}
function Start-Eye($dir) { $null = Start-Process -FilePath "$dir\wkappbot-core.exe" -ArgumentList 'eye' -PassThru -WindowStyle Hidden; for ($i = 0; $i -lt 60; $i++) { Start-Sleep 1; & "$dir\wkappbot.exe" --only-eye --version *> $null; if ($LASTEXITCODE -eq 0) { return $true } }; $false }
function Stop-Eye($dir) { & "$dir\wkappbot.exe" eye shutdown *> $null; Start-Sleep 3 }
Set-Location $Repo
$rows = @(); $detail = @()
$sys = Ms-List $git @('rev-parse', 'HEAD') $Calls; $sysConc = $null
function Conc-P50($exe, $argv) {
  $res = 1..32 | ForEach-Object -ThrottleLimit 32 -Parallel { $l = @(); for ($i = 0; $i -lt 8; $i++) { $psi = [Diagnostics.ProcessStartInfo]::new($using:exe); $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true; $psi.UseShellExecute = $false; $psi.WorkingDirectory = $using:Repo
      foreach ($a in $using:argv) { [void]$psi.ArgumentList.Add($a) }; $sw = [Diagnostics.Stopwatch]::StartNew(); $p = [Diagnostics.Process]::Start($psi); $e = $p.StandardError.ReadToEndAsync(); $null = $p.StandardOutput.ReadToEnd(); $p.WaitForExit(); $l += $sw.Elapsed.TotalMilliseconds }; $l }
  $s = @($res | Sort-Object); $s[[int]($s.Count * 0.5)]
}
$sysConc = Conc-P50 $git @('rev-parse', 'HEAD')
$rows += "| system git.exe | - | {0:N1} | {1:N1} | {2:N1} | 2 procs | 37 | 49.2 |" -f $sys[[int]($sys.Count / 2)], ($sys | Measure-Object -Average).Average, $sysConc
foreach ($pass in 1, 2) { foreach ($vd in Get-ChildItem (Join-Path $Root 'variants') -Directory | Sort-Object Name) {
  $dir = $vd.FullName; $name = $vd.Name; $size = (Get-Item "$dir\wkappbot.exe").Length
  if (-not (Start-Eye $dir)) { $rows += "| $name | $size | (eye did not come up) | | | | | |"; continue }
  $l = Ms-List "$dir\wkappbot.exe" @('git', 'rev-parse', 'HEAD') $Calls; $c = Conc-P50 "$dir\wkappbot.exe" @('git', 'rev-parse', 'HEAD'); $t = Trace-Names "$dir\wkappbot.exe" @('git', 'rev-parse', 'HEAD')
  $rows += "| {7}/pass{8} | {1:N0} | {2:N1} | {3:N1} | {4:N1} | 1 proc | {5} | {6} |" -f $name, $size, $l[[int]($l.Count / 2)], ($l | Measure-Object -Average).Average, $c, $t.loads, $t.mb, $name, $pass
  if ($pass -eq 1) { $detail += "- **$name** images ($($t.loads)): $($t.names)" }
  Stop-Eye $dir
} }
$hdr = @('| variant | wkappbot.exe bytes | median ms/call | mean ms/call | 32-way p50 ms | processes | image loads | mapped MB |', '|---|---|---|---|---|---|---|---|')
($hdr + $rows + '' + $detail) | Set-Content $Out; Get-Content $Out; if ($env:GITHUB_STEP_SUMMARY) { Get-Content $Out | Add-Content $env:GITHUB_STEP_SUMMARY }
