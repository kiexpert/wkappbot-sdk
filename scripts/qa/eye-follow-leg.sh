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
# Exact core format (EyeFollow.cs): [EYE-FOLLOW] <caller|caller-gone> hwnd=0x<HEX> -> (<x>,<y>) eye=<w>x<h>
$FollowRx = '\[EYE-FOLLOW\] (caller|caller-gone) hwnd=0x([0-9A-F]+) -> \((-?\d+),(-?\d+)\) eye=(\d+)x(\d+)'
function Parse-Follow([string]$Line) {
  if ($Line -notmatch $FollowRx) { return $null }
  [pscustomobject]@{ Why = $Matches[1]; Hwnd = $Matches[2]; X = [int]$Matches[3]; Y = [int]$Matches[4]; W = [int]$Matches[5]; H = [int]$Matches[6] }
}
if (-not $Bin) {
  $t = Get-FollowLines @('a', '[EYE-FOLLOW] x=1 y=2', 'b [EYE-FOLLOW] moved')
  $p = Parse-Follow '[EYE-FOLLOW] caller hwnd=0x1A2B -> (-12,34) eye=300x180'
  if ($t.Count -ne 2 -or $p.Why -ne 'caller' -or $p.Hwnd -ne '1A2B' -or $p.X -ne -12 -or $p.Y -ne 34 -or $p.W -ne 300 -or $p.H -ne 180 -or (Parse-Follow 'junk')) { Write-Host 'SELFTEST FAIL'; exit 1 }
  Write-Host 'SELFTEST PASS (eye-follow-leg helper)'; exit 0
}
Add-Type @'
using System; using System.Runtime.InteropServices;
public static class W32 {
  [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h, IntPtr a, int x, int y, int cx, int cy, uint f);
  [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);
  [DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern IntPtr FindWindow(string cls, string title);
  [StructLayout(LayoutKind.Sequential)] public struct RECT { public int L, T, R, B; }
}
'@
$st = (& $Bin eye status 2>&1 | Out-String).Trim()
Write-Host "eye status (first 3 lines): $((($st -split "`n") | Select-Object -First 3) -join ' | ')"
if ($st -notmatch 'follow-log=(\S+)') { Write-Host 'EYE-FOLLOW-LEG SKIP (core has no `eye status` follow-log line yet)'; exit 0 }
$log = $Matches[1]
# The Eye must be up before the command; tracking starts at the `skill list` call that hands it the caller HWND.
& $Bin eye tick 2>&1 | Out-Null
Start-Sleep -Seconds 3
$before = if (Test-Path $log) { @(Get-Content $log).Count } else { 0 }
# A console window the way a user opens one; the command runs inside it.
$title = 'WKQA-EYE-FOLLOW'
$p = Start-Process cmd.exe -ArgumentList '/k', "title $title & `"$((Resolve-Path $Bin).Path)`" skill list" -PassThru
$h = [IntPtr]::Zero
for ($i = 0; $i -lt 20 -and $h -eq [IntPtr]::Zero; $i++) {
  Start-Sleep -Milliseconds 500
  $h = [W32]::FindWindow('ConsoleWindowClass', $title)
  if ($h -eq [IntPtr]::Zero) { $h = [W32]::FindWindow($null, $title) }
  if ($h -eq [IntPtr]::Zero) { $p.Refresh(); $h = $p.MainWindowHandle }
}
if ($h -eq [IntPtr]::Zero) { Write-Host 'EYE-FOLLOW-LEG SKIP (no console window handle on this runner: cmd.exe has no top-level window in this session)'; Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue; exit 0 }
Write-Host "console window found hwnd=0x$($h.ToInt64().ToString('X'))"
Start-Sleep -Seconds 2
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
Write-Host "EYE-FOLLOW lines appended: $($new.Count) (log lines before=$before after=$($after.Count)); console hwnd=0x$($h.ToInt64().ToString('X'))"
$new | Select-Object -First 16 | ForEach-Object { Write-Host "  $_" }
$parsed = @($new | ForEach-Object { Parse-Follow $_ } | Where-Object { $_ })
$callers = @($parsed | Where-Object { $_.Why -eq 'caller' })
$mine = @($callers | Where-Object { $_.Hwnd -eq $h.ToInt64().ToString('X') })
$positions = @($mine | ForEach-Object { "$($_.X),$($_.Y)" } | Select-Object -Unique)
$gone = @($parsed | Where-Object { $_.Why -eq 'caller-gone' })
if ($callers.Count -eq 0) { Write-Host 'EYE-FOLLOW-LEG FAIL: no `caller` line at all (the launcher may not have resolved the cmd.exe console HWND as the caller; see the Eye HWND-RX line)'; exit 1 }
if ($mine.Count -eq 0) { Write-Host 'EYE-FOLLOW-LEG FAIL: the Eye followed another window, not the console we moved'; exit 1 }
if ($positions.Count -lt 2) { Write-Host "EYE-FOLLOW-LEG FAIL: only $($positions.Count) distinct follow position for 3 console moves"; exit 1 }
# Informational: expected top-left = (right - eyeW - 8, top + 8) before clamping; 100% DPI on the runner.
$last = $mine[-1]; $lastMove = $steps[-1]
Write-Host "last follow=($($last.X),$($last.Y)) eye=$($last.W)x$($last.H); console moved to ($($lastMove[0]),$($lastMove[1]))"
if ($gone.Count -eq 0) { Write-Host 'EYE-FOLLOW-LEG FAIL: no `caller-gone` line after the console window was closed'; exit 1 }
Write-Host "EYE-FOLLOW-LEG PASS (caller lines=$($mine.Count) distinct positions=$($positions.Count) caller-gone=$($gone.Count))"
exit 0
PSEOF
if ! command -v pwsh >/dev/null 2>&1; then echo "eye-follow-leg: pwsh not available, SKIP"; exit 0; fi
if [ $# -eq 0 ]; then pwsh -NoProfile -File "$ps1"; else pwsh -NoProfile -File "$ps1" -Bin "$1"; fi
