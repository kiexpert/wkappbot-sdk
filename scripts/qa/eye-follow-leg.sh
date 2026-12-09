#!/usr/bin/env bash
# Windows Eye-follow leg (owner 2026-12-09). The PowerShell body lives in this file (the repo ignores *.ps1).
# Usage: eye-follow-leg.sh [BIN]   no argument = helper self-test (exit 0; SKIP when pwsh is absent).
set -u
here=$(mktemp -d); ps1="$here/eye-follow-leg.ps1"
cat > "$ps1" <<'PSEOF'
# Windows Eye-follow leg (owner 2026-12-09). Proves, on a real Windows desktop session, that the Eye
# window follows a console window the user moves: run `wkappbot skill list` from a console window,
# move that window with user32, close it, then read the [EYE-FOLLOW] lines the core appends to
# <HQ>/logs/eye/eye-follow.log. Prints POSITIONS and status only (this repo is public).
# Exit 0 = PASS or SKIP (old core without `eye status` / no desktop); exit 1 = FAIL.
# Self-test with no arguments: checks the pure helper so script_selftest-style runs stay green.
param([string]$Bin = '')
$ErrorActionPreference = 'Stop'
function Get-FollowLines([string[]]$Lines) { @($Lines | Where-Object { $_ -match '\[EYE-FOLLOW\]' }) }
if (-not $Bin) {
  $t = Get-FollowLines @('a', '[EYE-FOLLOW] x=1 y=2', 'b [EYE-FOLLOW] moved')
  if ($t.Count -ne 2) { Write-Host 'SELFTEST FAIL'; exit 1 }
  Write-Host 'SELFTEST PASS (eye-follow-leg helper)'; exit 0
}
Add-Type @'
using System; using System.Runtime.InteropServices;
public static class W32 {
  [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h, IntPtr a, int x, int y, int cx, int cy, uint f);
  [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);
  [StructLayout(LayoutKind.Sequential)] public struct RECT { public int L, T, R, B; }
}
'@
$st = (& $Bin eye status 2>&1 | Out-String).Trim()
Write-Host "eye status: $($st.Split("`n")[0])"
if ($st -notmatch 'follow-log=(\S+)') { Write-Host 'EYE-FOLLOW-LEG SKIP (core has no `eye status` follow-log line yet)'; exit 0 }
$log = $Matches[1]
$before = if (Test-Path $log) { @(Get-Content $log).Count } else { 0 }
# A console window the way a user opens one; the command runs inside it.
$p = Start-Process cmd.exe -ArgumentList '/k', "`"$((Resolve-Path $Bin).Path)`" skill list" -PassThru
Start-Sleep -Seconds 4
$p.Refresh()
$h = $p.MainWindowHandle
if ($h -eq [IntPtr]::Zero) { Write-Host 'EYE-FOLLOW-LEG SKIP (no console window handle on this runner)'; exit 0 }
$steps = @(@(100, 100), @(400, 250), @(700, 120))
foreach ($s in $steps) {
  [void][W32]::SetWindowPos($h, [IntPtr]::Zero, $s[0], $s[1], 0, 0, 0x0001 -bor 0x0004)  # SWP_NOSIZE | SWP_NOZORDER
  $r = New-Object W32+RECT; [void][W32]::GetWindowRect($h, [ref]$r)
  Write-Host "MOVED console to x=$($r.L) y=$($r.T)"
  Start-Sleep -Seconds 2
}
Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue
Start-Sleep -Seconds 3
$after = if (Test-Path $log) { @(Get-Content $log) } else { @() }
$new = Get-FollowLines @($after | Select-Object -Skip $before)
Write-Host "EYE-FOLLOW lines appended: $($new.Count) (log lines before=$before after=$($after.Count))"
$new | Select-Object -First 12 | ForEach-Object { Write-Host "  $_" }
if ($new.Count -ge 1) { Write-Host 'EYE-FOLLOW-LEG PASS'; exit 0 }
Write-Host 'EYE-FOLLOW-LEG FAIL: moving the console window produced no [EYE-FOLLOW] line'
exit 1
PSEOF
if ! command -v pwsh >/dev/null 2>&1; then echo "eye-follow-leg: pwsh not available, SKIP"; exit 0; fi
if [ $# -eq 0 ]; then pwsh -NoProfile -File "$ps1"; else pwsh -NoProfile -File "$ps1" -Bin "$1"; fi
