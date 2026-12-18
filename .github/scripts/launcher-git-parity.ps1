# Byte parity of `wkappbot.exe git ...` against system git, run inside a checkout (cwd). Usage: launcher-git-parity.ps1 -Dir <dir with wkappbot.exe + wkappbot-core.exe> [-Eye]
# Every row: stdout bytes and exit code of wkappbot equal git's, and wkappbot spawned no git.exe (checked by the bench's ETW count, not here). Exit 1 when a row differs.
param([Parameter(Mandatory)][string]$Dir, [switch]$Eye)
$ErrorActionPreference = 'Continue'
function Run-Bytes($exe, $argv) {
  $psi = [Diagnostics.ProcessStartInfo]::new($exe); $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true; $psi.UseShellExecute = $false
  foreach ($a in $argv) { [void]$psi.ArgumentList.Add($a) }
  $p = [Diagnostics.Process]::Start($psi); $ms = [IO.MemoryStream]::new()
  $err = $p.StandardError.ReadToEndAsync(); $p.StandardOutput.BaseStream.CopyTo($ms); $p.WaitForExit(); $et = $err.Result
  return @{ bytes = $ms.ToArray(); rc = $p.ExitCode; err = $et }
}
$git = (Get-Command git.exe).Source; $wk = Join-Path $Dir 'wkappbot.exe'
if ($Eye) {
  Start-Process -FilePath (Join-Path $Dir 'wkappbot-core.exe') -ArgumentList 'eye' -WindowStyle Hidden | Out-Null
  $up = $false; for ($i = 0; $i -lt 60 -and -not $up; $i++) { Start-Sleep 1; & $wk --only-eye --version *> $null; $up = ($LASTEXITCODE -eq 0) }
  Write-Host "eye daemon up: $up"; if (-not $up) { exit 1 }
}
$cases = @(
  @('rev-parse','HEAD'), @('rev-parse','--show-toplevel'), @('rev-parse','--abbrev-ref','HEAD'), @('rev-parse','--absolute-git-dir'),
  @('status','--porcelain'), @('status','-s'), @('log','-1','--format=%H','HEAD'), @('log','-1','--format=%B','HEAD'), @('log','-1','--format=%s'), @('log','-3','--format=%H'),
  @('ls-files'), @('ls-tree','HEAD'), @('ls-tree','-r','HEAD','--','tools'), @('ls-tree','-r','--name-only','HEAD'),
  @('diff','--name-only'), @('diff','--cached','--name-only'), @('diff','--numstat'), @('diff','--name-only','--diff-filter=U'),
  @('merge-base','--is-ancestor','HEAD','HEAD'), @('merge-base','--is-ancestor','HEAD','no-such-ref'), @('cat-file','-e','HEAD'), @('cat-file','-e','no-such-ref'),
  @('rev-list','--count','HEAD'), @('branch','--show-current'), @('show','HEAD:README.md'), @('-C','tools','rev-parse','--show-toplevel')
)
$bad = 0; $rows = @()
foreach ($c in $cases) {
  $r = Run-Bytes $git $c; $pre = if ($Eye) { @() } else { @('--only-core') }   # DOWN: the launcher skips the pipe, the core answers cold
  $g = Run-Bytes $wk ($pre + @('git') + $c)
  $same = ($r.rc -eq $g.rc) -and ([Convert]::ToBase64String($r.bytes) -eq [Convert]::ToBase64String($g.bytes))
  if (-not $same) { $bad++; $txt = [Text.Encoding]::UTF8.GetString($g.bytes); if ($txt.Length -gt 400) { $txt = $txt.Substring(0, 200) + ' ...[cut]... ' + $txt.Substring($txt.Length - 150) }; $et = $g.err; if ($et.Length -gt 700) { $et = '[head cut]...' + $et.Substring($et.Length - 700) }; Write-Host ('DIFF-DETAIL git ' + ($c -join ' ') + ' STDERR[' + ($et -replace "`r", '<CR>' -replace "`n", '<LF>') + '] STDOUT => ' + ($txt -replace "`r", '<CR>' -replace "`n", '<LF>' -replace [char]27, '<ESC>')) }
  $rows += "| $(if ($Eye) {'up'} else {'down'}) | git $($c -join ' ') | $(if ($same) {'SAME'} else {'DIFF'}) | rc git=$($r.rc) wk=$($g.rc) | bytes git=$($r.bytes.Length) wk=$($g.bytes.Length) |"
}
$rows | ForEach-Object { Write-Host $_ }
if ($env:GITHUB_STEP_SUMMARY) { '| daemon | call | parity | exit codes | bytes |', '|---|---|---|---|---|' + $rows | Add-Content $env:GITHUB_STEP_SUMMARY }
if ($Eye) { & $wk eye shutdown *> $null }
Write-Host "PARITY $($cases.Count - $bad)/$($cases.Count)"
exit ([int]($bad -gt 0))
