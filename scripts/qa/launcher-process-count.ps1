# Counts every process one launcher command starts (Windows process-creation audit, event 4688), children of children included.
#   -Before / -After : published launcher folders of main and of the change;  -Core : the real wkappbot-core.exe
param([string]$Before, [string]$After, [string]$Core)
if (-not $After) { Write-Host 'usage: launcher-process-count.ps1 -Before DIR -After DIR -Core EXE (CI only)'; exit 0 }
$ErrorActionPreference = 'Stop'
auditpol /set /subcategory:"{0CCE922B-69AE-11D9-BED3-505054503030}" /success:enable | Out-Null
reg add 'HKLM\Software\Microsoft\Windows\CurrentVersion\Policies\System\Audit' /v ProcessCreationIncludeCmdLine_Enabled /t REG_DWORD /d 1 /f | Out-Null
$root = Join-Path $env:RUNNER_TEMP 'lpc'
$script:afterFails = 0
function Stop-Ours { Get-Process wkappbot, wkappbot-core -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue; Start-Sleep 2 }
function Measure-Command2($variant, $label, $exe, [string[]]$argv) {
    $since = Get-Date
    Start-Sleep -Milliseconds 300
    $psi = [System.Diagnostics.ProcessStartInfo]::new($exe)
    foreach ($a in $argv) { $psi.ArgumentList.Add($a) }
    $psi.UseShellExecute = $false; $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true; $psi.RedirectStandardInput = $true
    $psi.WorkingDirectory = $env:RUNNER_TEMP
    [void]$psi.Environment.Remove('WKAPPBOT_WORKER')
    $p = [System.Diagnostics.Process]::Start($psi); $rootPid = $p.Id
    $p.StandardInput.Close()
    $out = $p.StandardOutput.ReadToEndAsync(); $err = $p.StandardError.ReadToEndAsync()
    if (-not $p.WaitForExit(90000)) { $p.Kill($true) }
    [void][Threading.Tasks.Task]::WaitAll(@($out, $err), 5000)
    Start-Sleep 8   # background starts that happen after the command returned count too
    $events = @(Get-WinEvent -FilterHashtable @{ LogName = 'Security'; Id = 4688; StartTime = $since } -ErrorAction SilentlyContinue | Sort-Object RecordId)
    $ours = [ordered]@{}
    foreach ($e in $events) {
        $x = @{}; ([xml]$e.ToXml()).Event.EventData.Data | ForEach-Object { $x[$_.Name] = $_.'#text' }
        $id = [Convert]::ToInt64($x.NewProcessId, 16); $parent = [Convert]::ToInt64($x.ProcessId, 16)
        if ($id -eq $rootPid -or $ours.Contains([string]$parent)) {
            $cl = [string]$x.CommandLine -replace [regex]::Escape($root), '.'
            if ($cl.Length -gt 130) { $cl = $cl.Substring(0, 130) }
            $ours[[string]$id] = "{0} parent={1} :: {2}" -f (Split-Path $x.NewProcessName -Leaf), $(if ($id -eq $rootPid) { 'caller' } else { (Split-Path $x.ParentProcessName -Leaf) }), $cl
        }
    }
    Write-Host "RESULT $variant $label processes=$($ours.Count) rc=$($p.ExitCode) outBytes=$($out.Result.Length)"
    foreach ($v in $ours.Values) { Write-Host "PROC $variant $label $v" }
    if ($variant -eq 'after') {
        $cmds = @($ours.Values | Where-Object { $_ -match '^cmd\.exe ' }).Count
        $limit = if ($label -like 'refused-*') { 1 } elseif ($label -like 'version-*') { 1 } else { 0 }
        $ok = ($cmds -eq 0) -and ($limit -eq 0 -or $ours.Count -eq $limit) -and ($label -notlike 'refused-*' -or $p.ExitCode -eq 3)
        Write-Host ("RESULT after {0}-no-cmd-and-within-budget {1} cmd={2} processes={3}" -f $label, $(if ($ok) { 'PASS' } else { 'FAIL' }), $cmds, $ours.Count)
        if (-not $ok) { $script:afterFails++ }
    }
}
foreach ($variant in 'before', 'after') {
    $dir = if ($variant -eq 'before') { $Before } else { $After }
    $inst = Join-Path $root "$variant\inst"
    New-Item -ItemType Directory -Force -Path (Join-Path $inst 'wkappbot.hq\skills') | Out-Null
    Copy-Item (Join-Path $dir 'wkappbot.exe') $inst; Copy-Item $Core (Join-Path $inst 'wkappbot-core.exe')
    Set-Content -Path (Join-Path $inst '.wkappbot-code-install') -Value 'qa'
    if (Test-Path skills) { Copy-Item skills\* (Join-Path $inst 'wkappbot.hq\skills') -Recurse -Force }
    $exe = Join-Path $inst 'wkappbot.exe'
    $list = & $exe skill list 2>$null | Out-String
    Stop-Ours
    $id = [regex]::Match($list, '(?m)^\s*(?:[-*]\s*)?([a-z][a-z0-9]+(?:-[a-z0-9]+){2,})').Groups[1].Value
    if (-not $id) { $id = 'grap' }
    Write-Host "skill read id used: $id"
    foreach ($c in @(@('version', @('--version')), @('skill-read', @('skill', 'read', $id)), @('skill-list', @('skill', 'list')))) {
        Stop-Ours
        Measure-Command2 $variant "$($c[0])-cold" $exe $c[1]
        Measure-Command2 $variant "$($c[0])-again" $exe $c[1]
    }
    if ($variant -eq 'after') {
        Measure-Command2 $variant 'refused-ask' $exe @('ask', 'gpt', 'qa')
        Measure-Command2 $variant 'refused-only-core-ask' $exe @('--only-core', 'ask', 'gpt', 'qa')
    }
    Stop-Ours
}
Write-Host "RESULT process-summary after-fails=$script:afterFails"
exit $(if ($script:afterFails) { 1 } else { 0 })
