# Shared helpers for eye-pipe-stress.ps1 (dot-sourced, also inside ForEach-Object -Parallel runspaces).
function Invoke-L {
    param([string]$Exe, [string[]]$A, [int]$TimeoutMs = 60000, [hashtable]$Env = @{})
    $psi = [System.Diagnostics.ProcessStartInfo]::new($Exe)
    foreach ($x in $A) { [void]$psi.ArgumentList.Add($x) }
    $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true
    $psi.UseShellExecute = $false; $psi.CreateNoWindow = $true
    $psi.Environment['WKAPPBOT_PIPE_TRACE'] = '1'
    foreach ($k in $Env.Keys) { $psi.Environment[$k] = $Env[$k] }
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $p = [System.Diagnostics.Process]::Start($psi)
    $ms = [System.IO.MemoryStream]::new()
    $copy = $p.StandardOutput.BaseStream.CopyToAsync($ms)
    $errT = $p.StandardError.ReadToEndAsync()
    $hang = $false
    if (-not $p.WaitForExit($TimeoutMs)) { $hang = $true; try { $p.Kill($true) } catch {} }
    try { [void]$copy.Wait(2000) } catch {}
    $err = ''; try { if ($errT.Wait(2000)) { $err = $errT.Result } } catch {}
    $sw.Stop()
    $route = if ($err -match '\[PIPE\] route=(\w+)') { $Matches[1] } else { 'none' }
    [pscustomobject]@{ rc = $(if ($hang) { -1 } else { $p.ExitCode }); bytes = $ms.ToArray(); ms = $sw.Elapsed.TotalMilliseconds
                       route = $route; trace = (($err -split "`r?`n" | Where-Object { $_ -match '^\[(PIPE|launcher)\]' } | ForEach-Object { $_.Trim() }) -join ' ; '); reason = [bool]($err -match '\[launcher\] eye unavailable: .+, core spawned'); hang = $hang }
}
# the reply without the per-call LAUNCH header line (it carries a pid), as a stable SHA-256 hex string
function Get-ReplyHash {
    param([byte[]]$Bytes)
    $t = [System.Text.Encoding]::UTF8.GetString($Bytes)
    $keep = ($t -split "`r?`n") | Where-Object { $_ -notmatch '^\{"_":\s*"LAUNCH"' -and $_ -notmatch '^\[(CMD|ACT|LOG)\]' }
    $norm = [System.Text.Encoding]::UTF8.GetBytes((($keep -join "`n").Trim()))
    [System.BitConverter]::ToString([System.Security.Cryptography.SHA256]::HashData($norm)).Replace('-', '')
}
function Get-Pct {
    param([double[]]$V, [double]$P)
    if (-not $V -or $V.Count -eq 0) { return [double]::NaN }
    $s = $V | Sort-Object
    $i = [Math]::Min($s.Count - 1, [Math]::Max(0, [int][Math]::Ceiling($P * $s.Count) - 1))
    [Math]::Round($s[$i], 1)
}

# the reply as normalized text (no LAUNCH header), for the first-mismatch diagnostic
function Get-ReplyText {
    param([byte[]]$Bytes)
    $t = [System.Text.Encoding]::UTF8.GetString($Bytes)
    (($t -split "`r?`n") | Where-Object { $_ -notmatch '^\{"_":\s*"LAUNCH"' -and $_ -notmatch '^\[(CMD|ACT|LOG)\]' }) -join '|'
}
