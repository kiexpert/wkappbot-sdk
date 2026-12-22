# wkgit (a link to the launcher) against the real git: stdout bytes and exit code with no Eye and with the Eye up,
# then process counts and median times next to a released launcher.
#   -New / -Released : folders holding wkappbot.exe and wkappbot-core.exe
param([string]$New, [string]$Released)
if (-not $New) { Write-Host 'usage: wkgit-proof.ps1 -New DIR -Released DIR (CI only)'; exit 0 }
$ErrorActionPreference = 'Stop'
auditpol /set /subcategory:"{0CCE922B-69AE-11D9-BED3-505054503030}" /success:enable | Out-Null
$root = Join-Path $env:RUNNER_TEMP 'wkp'
function New-Dir($p) { New-Item -ItemType Directory -Force -Path $p | Out-Null; $p }
$dirs = @{}
foreach ($v in @(@('new', $New), @('released', $Released))) {
    $d = New-Dir "$root\$($v[0])"; $dirs[$v[0]] = $d
    Copy-Item "$($v[1])\wkappbot.exe", "$($v[1])\wkappbot-core.exe" $d
    Set-Content "$d\.wkappbot-code-install" 'qa'   # as a user's install has it
    if (Test-Path skills) { New-Dir "$d\wkappbot.hq\skills" | Out-Null; Copy-Item skills\* "$d\wkappbot.hq\skills" -Recurse -Force }
}
$link = New-Dir "$root\link"
New-Item -ItemType SymbolicLink -Path "$link\wkgit.exe" -Target "$($dirs.new)\wkappbot.exe" | Out-Null
$wkgit = "$link\wkgit.exe"
$gitRoot = "$env:ProgramFiles\Git"
$git = Get-ChildItem "$gitRoot\*\bin\git.exe" | Where-Object { $_.Directory.Parent.Name -match '64$|arm' } | Select-Object -First 1 -ExpandProperty FullName
Write-Host "PROOF real-git=$($git.Substring($gitRoot.Length)) on-path=$((& where.exe git) -join ';')"

$env:GIT_AUTHOR_NAME = 'qa'; $env:GIT_AUTHOR_EMAIL = 'qa@example.invalid'; $env:GIT_COMMITTER_NAME = 'qa'; $env:GIT_COMMITTER_EMAIL = 'qa@example.invalid'
$env:GIT_AUTHOR_DATE = '2026-01-01T00:00:00Z'; $env:GIT_COMMITTER_DATE = '2026-01-01T00:00:00Z'
$hangul = [string]::new([char[]](0xD55C, 0xAE00, 0x20, 0xC778, 0xC790))
$tricky = 'a b "q" z\'
$repo = New-Dir "$root\repo"
function G { & $git -C $repo @args; if ($LASTEXITCODE) { throw "git setup failed: $args" } }
G init -q -b main
$blob = [byte[]]::new(300000); [Random]::new(7).NextBytes($blob)
[IO.File]::WriteAllBytes("$repo\blob.bin", $blob)
[IO.File]::WriteAllText("$repo\q.txt", "$tricky`n$hangul`n")
New-Dir "$repo\sub" | Out-Null; Set-Content "$repo\sub\a.txt" 'a'
G add -A; G commit -qm "first line`n`nbody line"
Set-Content "$repo\b.txt" 'b'; G add b.txt; G commit -qm second
Add-Content "$repo\sub\a.txt" 'changed'; Set-Content "$repo\untracked.txt" 'u'
Copy-Item "$repo\.git\index" "$root\alt.index"
$env:GIT_INDEX_FILE = "$root\alt.index"; G add untracked.txt; $env:GIT_INDEX_FILE = $null; Remove-Item Env:GIT_INDEX_FILE -ErrorAction SilentlyContinue

function Start-Road($exe, [string[]]$argv, [byte[]]$stdin, [string]$cwd, [hashtable]$envx = @{}) {
    $psi = [Diagnostics.ProcessStartInfo]::new($exe)
    foreach ($a in $argv) { $psi.ArgumentList.Add($a) }
    $psi.WorkingDirectory = $cwd; $psi.UseShellExecute = $false
    $psi.RedirectStandardInput = $true; $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true
    [void]$psi.Environment.Remove('WKAPPBOT_WORKER')
    foreach ($k in $envx.Keys) { $psi.Environment[$k] = $envx[$k] }
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $p = [Diagnostics.Process]::Start($psi)
    $ms = [IO.MemoryStream]::new()
    $copy = $p.StandardOutput.BaseStream.CopyToAsync($ms); $err = $p.StandardError.ReadToEndAsync()
    try { if ($stdin) { $p.StandardInput.BaseStream.Write($stdin, 0, $stdin.Length) }; $p.StandardInput.Close() } catch { }
    if (-not $p.WaitForExit(60000)) { $p.Kill($true); return @{ rc = 'timeout'; ms = 60000; out = [byte[]]::new(0); err = ''; id = $p.Id } }
    $t = $sw.Elapsed.TotalMilliseconds
    [void]$copy.Wait(5000); [void]$err.Wait(5000)
    @{ rc = $p.ExitCode; ms = $t; out = $ms.ToArray(); err = $(if ($err.IsCompleted) { $err.Result } else { '' }); id = $p.Id }
}
function Test-Eye { [bool]([IO.Directory]::GetFiles('\\.\pipe\') -match 'WKAppBotCmdPipe') }
function Stop-Ours {
    Get-Process wkappbot, wkgit, wkappbot-core -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
    for ($i = 0; $i -lt 40 -and ((Get-Process wkappbot, wkgit, wkappbot-core -ErrorAction SilentlyContinue) -or (Test-Eye)); $i++) { Start-Sleep -Milliseconds 250 }
}
function Start-Eye($dir) {
    Stop-Ours
    [void](Start-Road "$dir\wkappbot.exe" @('eye', 'tick') $null $repo)
    for ($i = 0; $i -lt 30 -and -not (Test-Eye); $i++) { Start-Sleep 1 }
    Start-Sleep 3
    Write-Host "PROOF eye-pipe-up=$(Test-Eye)"
}
function Short($r) { $s = ($r.err + ' | ' + [Text.Encoding]::UTF8.GetString($r.out)) -replace '\s+', ' '; if ($s.Length -gt 220) { $s.Substring(0, 220) } else { $s } }

$cases = [ordered]@{
    'rev-parse-HEAD'      = @{ a = @('rev-parse', 'HEAD') }
    'rev-parse-toplevel'  = @{ a = @('rev-parse', '--show-toplevel') }
    'rev-parse-nosuchref' = @{ a = @('rev-parse', 'no-such-ref') }
    'status-porcelain'    = @{ a = @('status', '--porcelain') }
    'status-s'            = @{ a = @('status', '-s') }
    'ls-files'            = @{ a = @('ls-files') }
    'ls-files-s'          = @{ a = @('ls-files', '-s') }
    'ls-tree-r'           = @{ a = @('ls-tree', '-r', 'HEAD') }
    'log-B'               = @{ a = @('log', '-1', '--format=%B') }
    'diff-name-only'      = @{ a = @('diff', '--name-only') }
    'merge-base-true'     = @{ a = @('merge-base', '--is-ancestor', 'HEAD~1', 'HEAD') }
    'merge-base-false'    = @{ a = @('merge-base', '--is-ancestor', 'HEAD', 'HEAD~1') }
    'cat-file-e-hit'      = @{ a = @('cat-file', '-e', 'HEAD:blob.bin') }
    'cat-file-e-miss'     = @{ a = @('cat-file', '-e', 'HEAD:nothing') }
    'cat-file-blob'       = @{ a = @('cat-file', 'blob', 'HEAD:blob.bin') }
    'show-binary'         = @{ a = @('show', 'HEAD:blob.bin') }
    'hash-object-stdin'   = @{ a = @('hash-object', '--stdin'); in = $blob }
    'args-echo'           = @{ a = @('rev-parse', '--sq-quote', 'two words', $tricky, "it's", 'trail\') }
    'args-grep'           = @{ a = @('grep', '-n', '-F', '-e', $tricky, '--', 'q.txt') }
    'hangul-echo'         = @{ a = @('rev-parse', '--sq-quote', $hangul) }
    'hangul-grep'         = @{ a = @('grep', '-n', '-F', '-e', $hangul, '--', 'q.txt') }
    'index-file-ls'       = @{ a = @('ls-files'); env = @{ GIT_INDEX_FILE = "$root\alt.index" } }
    'index-file-status'   = @{ a = @('status', '--porcelain'); env = @{ GIT_INDEX_FILE = "$root\alt.index" } }
}
function Report($state, $name, $ok, $g, $w) {
    Write-Host ("RESULT {0} {1} {2} git rc={3} bytes={4} / wkgit rc={5} bytes={6}" -f $state, $name, $(if ($ok) { 'PASS' } else { 'FAIL' }), $g.rc, $g.out.Length, $w.rc, $w.out.Length)
    if (-not $ok) { Write-Host "DETAIL $state $name :: $(Short $w)"; $script:fails++ }
}
$script:fails = 0
foreach ($state in 'no-eye', 'eye-up') {
    if ($state -eq 'eye-up') { Start-Eye $dirs.new } else { Stop-Ours }
    foreach ($name in $cases.Keys) {
        if ($state -eq 'no-eye') { Stop-Ours }
        $c = $cases[$name]; $e = if ($c.env) { $c.env } else { @{} }
        $g = Start-Road $git $c.a $c.in $repo $e
        $w = Start-Road $wkgit $c.a $c.in $repo $e
        Report $state $name ($g.rc -eq $w.rc -and [Convert]::ToBase64String($g.out) -ceq [Convert]::ToBase64String($w.out)) $g $w
    }
    # add and commit: the same change in two copies of the repository, then the resulting index and commit are compared.
    if ($state -eq 'no-eye') { Stop-Ours }
    $a = "$root\$state-git"; $b = "$root\$state-wkgit"
    Copy-Item $repo $a -Recurse; Copy-Item $repo $b -Recurse
    foreach ($step in @(, @('add-write', @('add', 'untracked.txt'))) + @(, @('commit-write', @('commit', '-m', "msg $hangul $tricky")))) {
        $g = Start-Road $git $step[1] $null $a; $w = Start-Road $wkgit $step[1] $null $b
        $sa = (& $git -C $a ls-files -s) + (& $git -C $a log -1 --format=%H); $sb = (& $git -C $b ls-files -s) + (& $git -C $b log -1 --format=%H)
        Report $state $step[0] ($g.rc -eq $w.rc -and [Convert]::ToBase64String($g.out) -ceq [Convert]::ToBase64String($w.out) -and ($sa -join "`n") -ceq ($sb -join "`n")) $g $w
    }
    Write-Host "PROOF $state eye-after-cases=$(Test-Eye)"
}

function Count-Processes($exe, [string[]]$argv) {
    $since = Get-Date; Start-Sleep -Milliseconds 300
    $r = Start-Road $exe $argv $null $repo
    Start-Sleep 6
    $ids = @{}; $names = @(); $ids[[long]$r.id] = 1
    foreach ($e in @(Get-WinEvent -FilterHashtable @{ LogName = 'Security'; Id = 4688; StartTime = $since } -ErrorAction SilentlyContinue | Sort-Object RecordId)) {
        $x = @{}; ([xml]$e.ToXml()).Event.EventData.Data | ForEach-Object { $x[$_.Name] = $_.'#text' }
        $id = [Convert]::ToInt64($x.NewProcessId, 16); $parent = [Convert]::ToInt64($x.ProcessId, 16)
        if ($id -eq $r.id -or $ids.ContainsKey($parent)) { $ids[$id] = 1; $names += (Split-Path $x.NewProcessName -Leaf) }
    }
    @{ n = $names.Count; names = ($names -join '+'); rc = $r.rc; bytes = $r.out.Length }
}
Stop-Ours
$list = [Text.Encoding]::UTF8.GetString((Start-Road "$($dirs.new)\wkappbot.exe" @('skill', 'list') $null $repo).out)
$id = [regex]::Match($list, '(?m)^\s*(?:[-*]\s*)?([a-z][a-z0-9]+(?:-[a-z0-9]+){2,})').Groups[1].Value
if (-not $id) { $id = 'grap' }
foreach ($state in 'cold', 'warm') {
    foreach ($v in 'released', 'new') {
        if ($state -eq 'warm') { Start-Eye $dirs[$v] }
        $exe = "$($dirs[$v])\wkappbot.exe"
        $rows = @(@('--version', $exe, @('--version'), $false), @('skill-read', $exe, @('skill', 'read', $id), $false), @('skill-list', $exe, @('skill', 'list'), $false), @('git-rev-parse', $exe, @('git', 'rev-parse', 'HEAD'), $true))
        if ($v -eq 'new') { $rows += , @('wkgit-rev-parse', $wkgit, @('rev-parse', 'HEAD'), $true); $rows += , @('real-git-rev-parse', $git, @('rev-parse', 'HEAD'), $true) }
        foreach ($row in $rows) {
            if ($state -eq 'cold') { Stop-Ours }
            $c = Count-Processes $row[1] $row[2]
            $time = ''
            if ($row[3]) {
                $t = @()
                for ($i = 0; $i -lt 10; $i++) { if ($state -eq 'cold') { Stop-Ours }; $t += (Start-Road $row[1] $row[2] $null $repo).ms }
                $s = @($t | Sort-Object); $time = " median={0:N0}ms" -f (($s[4] + $s[5]) / 2)
            }
            Write-Host "COUNT $state $v $($row[0]) processes=$($c.n) ($($c.names)) rc=$($c.rc) bytes=$($c.bytes)$time"
        }
    }
}
Stop-Ours
Write-Host "RESULT wkgit-summary fails=$script:fails"
exit $(if ($script:fails) { 1 } else { 0 })
