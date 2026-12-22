# Windows proof for the launcher behind a symlink. Run by .github/workflows/launcher-symlink-proof.yml.
#   -Before / -After : folders holding the published launcher of main (optional) and of the change
#   -Stub            : folder with the argument-echo stand-in for wkappbot-core.exe
#   -Core            : the real wkappbot-core.exe (version / skill list / timing)
param([string]$Before, [string]$After, [string]$Stub, [string]$Core)
if (-not $After) { Write-Host 'usage: launcher-symlink-proof.ps1 -Before DIR -After DIR -Stub DIR -Core EXE (CI only)'; exit 0 }
$ErrorActionPreference = 'Stop'
$root = Join-Path $env:RUNNER_TEMP 'lsp'
$script:afterFails = 0
function Result($variant, $case, $ok, $detail) {
    Write-Host ("RESULT {0} {1} {2} {3}" -f $variant, $case, $(if ($ok) { 'PASS' } else { 'FAIL' }), $detail)
    if (-not $ok -and $variant -eq 'after') { $script:afterFails++ }
}
function Invoke-Exe([string]$exe, [string[]]$argv, [hashtable]$envx = @{}) {
    $psi = [System.Diagnostics.ProcessStartInfo]::new($exe)
    foreach ($a in $argv) { $psi.ArgumentList.Add($a) }
    $psi.UseShellExecute = $false; $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true; $psi.RedirectStandardInput = $true
    $psi.StandardOutputEncoding = [Text.Encoding]::UTF8; $psi.StandardErrorEncoding = [Text.Encoding]::UTF8
    $psi.WorkingDirectory = $env:RUNNER_TEMP
    $psi.Environment['WKAPPBOT_WORKER'] = '1'
    [void]$psi.Environment.Remove('WKAPPBOT_OUTPUT_BUDGET')
    foreach ($k in $envx.Keys) { $psi.Environment[$k] = $envx[$k] }
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $p = [System.Diagnostics.Process]::Start($psi)
    $p.StandardInput.Close()
    $out = $p.StandardOutput.ReadToEndAsync(); $err = $p.StandardError.ReadToEndAsync()
    if (-not $p.WaitForExit(90000)) { $p.Kill($true); return @{ rc = 'timeout'; out = ''; err = ''; ms = 90000 } }
    $ms = $sw.Elapsed.TotalMilliseconds
    [void][Threading.Tasks.Task]::WaitAll(@($out, $err), 10000)
    @{ rc = $p.ExitCode; out = $(if ($out.IsCompleted) { $out.Result } else { '' }); err = $(if ($err.IsCompleted) { $err.Result } else { '' }); ms = $ms }
}
function New-Install($name, $launcherDir, [bool]$stubCore, [bool]$marker) {
    $inst = Join-Path $root "$name\inst"; $link = Join-Path $root "$name\link"; $hard = Join-Path $root "$name\hard"
    New-Item -ItemType Directory -Force -Path $inst, $link, $hard | Out-Null
    Copy-Item (Join-Path $launcherDir 'wkappbot.exe') $inst
    if ($stubCore) { Copy-Item (Join-Path $Stub '*') $inst -Recurse -Force } else { Copy-Item $Core (Join-Path $inst 'wkappbot-core.exe') }
    if ($marker) { Set-Content -Path (Join-Path $inst '.wkappbot-code-install') -Value 'qa' }
    New-Item -ItemType SymbolicLink -Path (Join-Path $link 'wkappbot.exe') -Target (Join-Path $inst 'wkappbot.exe') | Out-Null
    New-Item -ItemType SymbolicLink -Path (Join-Path $link 'a11y.exe') -Target (Join-Path $inst 'wkappbot.exe') | Out-Null
    New-Item -ItemType HardLink -Path (Join-Path $hard 'wkappbot.exe') -Target (Join-Path $inst 'wkappbot.exe') | Out-Null
    New-Item -ItemType SymbolicLink -Path (Join-Path $link 'wkchat.exe') -Target (Join-Path $inst 'wkappbot.exe') | Out-Null
    New-Item -ItemType HardLink -Path (Join-Path $hard 'wkchat.exe') -Target (Join-Path $inst 'wkappbot.exe') | Out-Null
    @{ wkchatSymlink = (Join-Path $link 'wkchat.exe'); wkchatHardlink = (Join-Path $hard 'wkchat.exe'); direct = (Join-Path $inst 'wkappbot.exe'); symlink = (Join-Path $link 'wkappbot.exe'); hardlink = (Join-Path $hard 'wkappbot.exe'); busybox = (Join-Path $link 'a11y.exe'); inst = $inst }
}
function Get-StubArgs($out) {
    @($out -split "`n" | Where-Object { $_.StartsWith('ARG:') } | ForEach-Object { [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($_.Substring(4).Trim())) })
}
function Tail($r) { ($r.err + ' ' + $r.out) -replace '\s+', ' ' | ForEach-Object { if ($_.Length -gt 160) { $_.Substring($_.Length - 160) } else { $_ } } }

$korean = [string]::new([char[]](0xD55C, 0xAE00, 0x20, 0xC778, 0xC790))
$tricky = @('probe', 'two words', 'say "hi"', "it's", $korean, "line1`nline2", 'trail\', '%PATH% & | < > ^')
foreach ($variant in @($(if ($Before) { 'before' }), 'after') | Where-Object { $_ }) {
    $dir = if ($variant -eq 'before') { $Before } else { $After }
    $st = New-Install "$variant-stub" $dir $true $true
    $dev = New-Install "$variant-dev" $dir $true $false
    foreach ($how in 'direct', 'symlink', 'hardlink') {
        $r = Invoke-Exe $st[$how] $tricky
        $got = Get-StubArgs $r.out
        $same = ($got.Count -eq $tricky.Count) -and -not (Compare-Object $got $tricky -SyncWindow 0 -CaseSensitive)
        Result $variant "$how-args" ($r.rc -eq 0 -and $same) "rc=$($r.rc) got=$($got.Count)/$($tricky.Count) $(if (-not $same) { Tail $r })"
        $r = Invoke-Exe $st[$how] @('probe', '--stub-exit=7')
        Result $variant "$how-exitcode" ($r.rc -eq 7) "rc=$($r.rc)"
        $r = Invoke-Exe $st[$how] @('probe')
        Result $variant "$how-budget-default" ($r.out -match '(?m)^BUDGET:7777\s*$') "rc=$($r.rc)"
        $r = Invoke-Exe $st[$how] @('probe') @{ WKAPPBOT_OUTPUT_BUDGET = '123' }
        Result $variant "$how-budget-explicit" ($r.out -match '(?m)^BUDGET:123\s*$') "rc=$($r.rc)"
        foreach ($verb in 'ask', 'AGENT', 'Chat') {
            $r = Invoke-Exe $st[$how] @($verb, 'gpt', 'qa')
            $lines = @($r.err -split "`n" | Where-Object { $_.Trim() })
            Result $variant "$how-refuse-$verb" ($r.rc -eq 3 -and $lines.Count -eq 1 -and $r.out -notmatch 'STUB') "rc=$($r.rc) stderrLines=$($lines.Count) coreRan=$($r.out -match 'STUB')"
        }
        $r = Invoke-Exe $dev[$how] @('ask', 'gpt', 'qa')
        Result $variant "$how-devcopy-ask-unchanged" ($r.rc -ne 3 -and $r.out -notmatch 'BUDGET:7777') "rc=$($r.rc) coreRan=$($r.out -match 'STUB')"
    }
    # The refusal tests the command that would really run: launcher flags, --args-file and busybox names included.
    $argsFile = Join-Path $root "$variant-args.txt"
    Set-Content -Path $argsFile -Value @('ask', 'gpt', 'qa') -Encoding utf8NoBOM
    $refusals = [ordered]@{
        'only-core-ask'    = @($st.direct, @('--only-core', 'ask', 'gpt', 'qa'))
        'two-flags-agent'  = @($st.symlink, @('--only-core', '--stderr', 'agent', 'qa'))
        'timeout-ask'      = @($st.direct, @('--timeout', '5', '--timeout-exit', '9', 'ask', 'qa'))
        'sudo-chat'        = @($st.direct, @('--sudo', 'chat', 'qa'))
        'core-flag-ask'    = @($st.direct, @('--core', 'other.exe', 'ASK', 'qa'))
        'args-file-ask'    = @($st.direct, @('--args-file', $argsFile))
        'wkchat-symlink'   = @($st.wkchatSymlink, @('qa'))
        'wkchat-hardlink'  = @($st.wkchatHardlink, @('claude', 'qa'))
        'wkchat-noargs'    = @($st.wkchatSymlink, @())
        'chat-provider'    = @($st.direct, @('chat', 'codex', 'qa'))
    }
    foreach ($k in $refusals.Keys) {
        $r = Invoke-Exe $refusals[$k][0] $refusals[$k][1]
        $lines = @($r.err -split "`n" | Where-Object { $_.Trim() })
        Result $variant "refuse-$k" ($r.rc -eq 3 -and $lines.Count -eq 1 -and $r.out -notmatch 'STUB') "rc=$($r.rc) stderrLines=$($lines.Count) coreRan=$($r.out -match 'STUB')"
    }
    foreach ($ok in @(, @('skill', 'search', 'ask')) + @(, @('skill', 'read', 'agent-cmd')) + @(, @('--only-core', 'skill', 'search', 'chat'))) {
        $r = Invoke-Exe $st.direct $ok
        Result $variant "allow-$($ok -join '-')" ($r.rc -eq 0 -and $r.out -match 'STUB') "rc=$($r.rc) coreRan=$($r.out -match 'STUB')"
    }

    $r = Invoke-Exe $st['busybox'] @('qa-word')
    $got = Get-StubArgs $r.out
    Result $variant 'busybox-symlink-a11y' ($got.Count -ge 2 -and $got[0] -eq 'a11y' -and $got[1] -eq 'qa-word') "rc=$($r.rc) got=$($got -join '|')"

    $real = New-Install "$variant-real" $dir $false $true
    foreach ($how in 'direct', 'symlink', 'hardlink') {
        foreach ($cmd in @(, @('--version')) + @(, @('skill', 'list'))) {
            $r = Invoke-Exe $real[$how] $cmd
            Result $variant "$how-$($cmd -join '-')" ($r.rc -eq 0) "rc=$($r.rc) ms=$([int]$r.ms) $(if ($r.rc -ne 0) { Tail $r })"
        }
    }

    $fromCore = (Invoke-Exe (Join-Path $real.inst 'wkappbot-core.exe') @('--version')).out
    $vi = [Diagnostics.FileVersionInfo]::GetVersionInfo((Join-Path $real.inst 'wkappbot-core.exe'))
    foreach ($how in 'direct', 'symlink', 'hardlink') {
        $r = Invoke-Exe $real[$how] @('--version')
        Result $variant "$how-version-same-as-core" ($r.out -ceq $fromCore -and $r.rc -eq 0) "launcher=[$($r.out.Trim())] core=[$($fromCore.Trim())] product=[$($vi.ProductVersion)]"
    }

    # Speed: 20 runs each, median and max in ms. wkappbot.cmd here is a minimal stand-in shim for the installed one.
    $shim = Join-Path $real.inst 'wkappbot.cmd'
    Set-Content -Path $shim -Value '@"%~dp0wkappbot.exe" %*' -Encoding ascii
    $cases = [ordered]@{
        'cmd-exit'     = @("$env:SystemRoot\System32\cmd.exe", @('/c', 'exit'))
        'cmd-shim'     = @("$env:SystemRoot\System32\cmd.exe", @('/c', $shim, '--version'))
        'exe-direct'   = @($real.direct, @('--version'))
        'exe-symlink'  = @($real.symlink, @('--version'))
    }
    foreach ($k in $cases.Keys) {
        $times = @(); $bad = 0
        for ($i = 0; $i -lt 20; $i++) { $r = Invoke-Exe $cases[$k][0] $cases[$k][1]; $times += $r.ms; if ($r.rc -ne 0) { $bad++ } }
        $sorted = @($times | Sort-Object)
        Write-Host ("RESULT {0} speed-{1} median={2}ms max={3}ms nonzero={4}/20" -f $variant, $k, [int](($sorted[9] + $sorted[10]) / 2), [int]$sorted[19], $bad)
        if ($k -like 'exe-*' -and (($sorted[9] + $sorted[10]) / 2) -gt 1000) {
            $r = Invoke-Exe $cases[$k][0] $cases[$k][1] @{ WKAPPBOT_PROFILE = '1' }
            $r.err -split "`n" | Where-Object { $_ -match '\[LAUNCHER\]' } | ForEach-Object { Write-Host "PROFILE $variant $k $($_.Trim())" }
        }
    }
    Get-Process wkappbot-core -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
}
Write-Host "RESULT summary after-fails=$script:afterFails"
exit $(if ($script:afterFails) { 1 } else { 0 })
