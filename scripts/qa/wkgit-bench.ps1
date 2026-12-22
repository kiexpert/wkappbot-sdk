# Measures git roads on Windows: processes started per command and median milliseconds, plus a byte check of wkgit.
#   -New : folder with the launcher built from this branch;  -Released : folder with the released wkappbot.exe
#   -Core : the released wkappbot-core.exe
param([string]$New, [string]$Released, [string]$Core)
if (-not $New) { Write-Host 'usage: wkgit-bench.ps1 -New DIR -Released DIR -Core EXE (CI only)'; exit 0 }
$ErrorActionPreference = 'Stop'
auditpol /set /subcategory:"{0CCE922B-69AE-11D9-BED3-505054503030}" /success:enable | Out-Null
$root = Join-Path $env:RUNNER_TEMP 'gitbench'
function New-Dir($p) { New-Item -ItemType Directory -Force -Path $p | Out-Null; $p }
$newDir = New-Dir "$root\new"; $relDir = New-Dir "$root\released"; $link = New-Dir "$root\link"
Copy-Item "$New\wkappbot.exe", $Core $newDir
Copy-Item "$Released\wkappbot.exe", $Core $relDir
New-Item -ItemType SymbolicLink -Path "$link\wkgit.exe" -Target "$newDir\wkappbot.exe" | Out-Null

$gitRoot = "$env:ProgramFiles\Git"
# The real git beside the wrapper: its folder is mingw64 or ucrt64, depending on the Git for Windows version.
$mingw = Get-ChildItem "$gitRoot\*\bin\git.exe" | Where-Object { $_.Directory.Parent.Name -match '64$|arm' } | Select-Object -First 1 -ExpandProperty FullName
if (-not $mingw) { throw "no real git.exe under $gitRoot" }
$realLabel = 'Git\' + $mingw.Substring($gitRoot.Length + 1)
Write-Host "BENCH real-git=$realLabel version=$(& $mingw --version)"
$repo = New-Dir "$root\repo"
& $mingw -C $repo init -q
$blob = [byte[]]::new(300000); [Random]::new(7).NextBytes($blob)
[IO.File]::WriteAllBytes("$repo\blob.bin", $blob)
Set-Content "$repo\a.txt" 'a'
& $mingw -C $repo add -A; & $mingw -C $repo -c user.name=qa -c user.email=qa@example.invalid commit -qm qa
if ($LASTEXITCODE) { throw 'could not create the test repository' }

function Start-Road($exe, [string[]]$argv, [byte[]]$stdin) {
    $psi = [Diagnostics.ProcessStartInfo]::new($exe)
    foreach ($a in $argv) { $psi.ArgumentList.Add($a) }
    $psi.WorkingDirectory = $repo; $psi.UseShellExecute = $false
    $psi.RedirectStandardInput = $true; $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true
    [void]$psi.Environment.Remove('WKAPPBOT_WORKER')
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $p = [Diagnostics.Process]::Start($psi)
    try { if ($stdin) { $p.StandardInput.BaseStream.Write($stdin, 0, $stdin.Length) }; $p.StandardInput.Close() } catch { }   # a child that exits early closes the pipe
    $ms = [IO.MemoryStream]::new()
    $copy = $p.StandardOutput.BaseStream.CopyToAsync($ms); $err = $p.StandardError.ReadToEndAsync()
    if (-not $p.WaitForExit(60000)) { $p.Kill($true); return @{ rc = 'timeout'; ms = 60000; out = [byte[]]::new(0); err = ''; id = $p.Id } }
    $t = $sw.Elapsed.TotalMilliseconds
    [void]$copy.Wait(5000); [void]$err.Wait(5000)
    @{ rc = $p.ExitCode; ms = $t; out = $ms.ToArray(); err = $(if ($err.IsCompleted) { $err.Result } else { '' }); id = $p.Id }
}
function Count-Processes($exe, [string[]]$argv) {
    $since = Get-Date; Start-Sleep -Milliseconds 300
    $r = Start-Road $exe $argv $null
    Start-Sleep 3
    $ids = @{}; $names = @(); $ids[[long]$r.id] = 1
    foreach ($e in @(Get-WinEvent -FilterHashtable @{ LogName = 'Security'; Id = 4688; StartTime = $since } -ErrorAction SilentlyContinue | Sort-Object RecordId)) {
        $x = @{}; ([xml]$e.ToXml()).Event.EventData.Data | ForEach-Object { $x[$_.Name] = $_.'#text' }
        $id = [Convert]::ToInt64($x.NewProcessId, 16); $parent = [Convert]::ToInt64($x.ProcessId, 16)
        if ($id -eq $r.id -or $ids.ContainsKey($parent)) { $ids[$id] = 1; $names += (Split-Path $x.NewProcessName -Leaf) }
    }
    @{ n = $names.Count; names = ($names -join '+') }
}
function Stop-Ours { Get-Process wkappbot, wkappbot-core -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue; Start-Sleep 2 }
function Measure-Road($state, $name, $exe, [string[]]$prefix) {
    foreach ($cmd in @(, @('rev-parse', 'HEAD')) + @(, @('status', '--porcelain'))) {
        $argv = $prefix + $cmd
        $want = [Convert]::ToBase64String((Start-Road $mingw $cmd $null).out)
        $count = Count-Processes $exe $argv
        $times = @(); $bad = 0; $last = $null
        for ($i = 0; $i -lt 10; $i++) { $last = Start-Road $exe $argv $null; $times += $last.ms; if ($last.rc -ne 0 -or [Convert]::ToBase64String($last.out) -cne $want) { $bad++ } }
        $s = @($times | Sort-Object)
        Write-Host ("BENCH {0} | {1} | {2} | processes={3} ({4}) | median={5:N0}ms max={6:N0}ms | wrong={7}/10 rc={8}" -f $state, $name, ($cmd -join ' '), $count.n, $count.names, (($s[4] + $s[5]) / 2), $s[9], $bad, $last.rc)
        if ($bad) { Write-Host ("BENCH-ERR {0} {1} :: {2}" -f $state, $name, (($last.err + [Text.Encoding]::UTF8.GetString($last.out)) -replace '\s+', ' ')) }
    }
}
$roads = @(
    @('Git\cmd\git.exe', "$gitRoot\cmd\git.exe", @()),
    @($realLabel, $mingw, @()),
    @('core git', "$newDir\wkappbot-core.exe", @('git')),
    @('new launcher as wkgit', "$link\wkgit.exe", @()),
    @('new launcher git', "$newDir\wkappbot.exe", @('git')),
    @('released launcher git', "$relDir\wkappbot.exe", @('git'))
)
Stop-Ours
foreach ($r in $roads) { Stop-Ours; Measure-Road 'no-eye' $r[0] $r[1] $r[2] }

# Resident core: bring the Eye up through the released launcher, then repeat the launcher roads.
Stop-Ours
[void](Start-Road "$relDir\wkappbot.exe" @('eye', 'tick') $null)
$up = $false
for ($i = 0; $i -lt 30 -and -not $up; $i++) { $up = [IO.Directory]::GetFiles('\\.\pipe\') -match 'WKAppBotCmdPipe'; if (-not $up) { Start-Sleep 1 } }
Write-Host "BENCH eye-pipe-up=$([bool]$up)"
foreach ($r in $roads[2..5]) { Measure-Road 'eye-up' $r[0] $r[1] $r[2] }

# wkgit must pass bytes, standard input and the exit code unchanged.
function Same($label, [string[]]$argv, [byte[]]$stdin) {
    $a = Start-Road $mingw $argv $stdin; $b = Start-Road "$link\wkgit.exe" $argv $stdin
    $ok = $a.rc -eq $b.rc -and [Convert]::ToBase64String($a.out) -ceq [Convert]::ToBase64String($b.out)
    Write-Host ("CHECK {0} {1} git rc={2} bytes={3} / wkgit rc={4} bytes={5}" -f $label, $(if ($ok) { 'PASS' } else { 'FAIL' }), $a.rc, $a.out.Length, $b.rc, $b.out.Length)
    if (-not $ok) { Write-Host ("CHECK-ERR {0} :: {1}" -f $label, ($b.err -replace '\s+', ' ')) }
}
Stop-Ours
Same 'binary-blob' @('cat-file', 'blob', 'HEAD:blob.bin') $null
Same 'stdin' @('hash-object', '--stdin') $blob
Same 'exit-code' @('rev-parse', '--verify', '-q', 'nothing') $null
Same 'binary-show' @('show', 'HEAD:blob.bin') $null
Same 'ls-files-plain' @('ls-files') $null
Same 'add-write' @('add', 'a.txt') $null
Same 'ls-files' @('ls-files', '-s') $null
Same 'args' @('log', '-1', '--format=%s "q" %an%x00', '--', 'a.txt') $null
Stop-Ours
