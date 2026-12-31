# defender-state.ps1 -- what the antivirus of this runner is doing, for the company-install table.
#   -Read     write the state to GITHUB_ENV as DEFENDER_STATE. The fault is often short, so the state is read up to 6 times,
#             10 s apart; a runner whose Defender service still does not answer is named
#             as such (a warning and the table row); the install is still tested. Any other error stops the step.
#   (nothing) self-test with stand-in cmdlets (script-selftest runs every changed script this way).
param([switch]$Read)
$ErrorActionPreference = 'Stop'

function Get-DefenderState([int]$Tries = 6, [int]$PauseSeconds = 10) {
    for ($try = 1; ; $try++) {
        try {
            $st = Get-MpComputerStatus
            $p = Get-MpPreference
            break
        } catch {
            # 0x800106ba: the service does not answer (seen right after real-time scanning was switched on)
            $svc = Get-Service WinDefend -ErrorAction SilentlyContinue
            if ($svc -and "$_" -notmatch '0x800106ba') { throw }
            if ($svc -and $try -lt $Tries) { Start-Sleep -Seconds $PauseSeconds; continue }
            $why = if ($svc) { "WinDefend is $($svc.Status), error 0x800106ba" } else { 'this runner has no WinDefend service' }
            return "NO DEFENDER ($why): real-time scanning is NOT part of this leg"
        }
    }
    $n = @(@($p.ExclusionPath) + @($p.ExclusionProcess) + @($p.ExclusionExtension) | Where-Object { $_ }).Count
    return "real-time=$($st.RealTimeProtectionEnabled) exclusions=$n tamper=$($st.IsTamperProtected)"
}

if ($Read) {
    $state = Get-DefenderState
    Write-Output $state
    if ($state -like 'NO DEFENDER*') { Write-Output "::warning title=No Defender on this runner::$state" }
    "DEFENDER_STATE=$state" | Out-File -FilePath $env:GITHUB_ENV -Append -Encoding ascii
    exit 0
}

# ---- self-test: functions take the place of the cmdlets ----
$script:fault = ''
$script:service = 'Running'
function Get-MpComputerStatus { [pscustomobject]@{ RealTimeProtectionEnabled = $true; IsTamperProtected = $false } }
function Get-MpPreference {
    $script:reads++
    if ($script:fault -and $script:reads -le $script:failing) { throw $script:fault }
    [pscustomobject]@{ ExclusionPath = @(); ExclusionProcess = $null; ExclusionExtension = @() }
}
function Get-Service { if ($script:service) { [pscustomobject]@{ Status = $script:service } } }
function Start-Sleep { param([int]$Seconds) $script:waited += $Seconds }  # no real waits here

$pass = 0; $total = 0
function Row([string]$Name, [string]$Fault, [string]$Service, [string]$Want, [int]$Failing = 99, [int]$Waited = -1) {
    $script:fault = $Fault; $script:service = $Service; $script:failing = $Failing; $script:total++
    $script:reads = 0; $script:waited = 0
    try { $got = Get-DefenderState } catch { $got = 'THROWN' }
    if ($got -like $Want -and ($Waited -lt 0 -or $script:waited -eq $Waited)) { $script:pass++; Write-Output "PASS $Name" } else { Write-Output "FAIL $Name -- got '$got'" }
}
$gone = 'Operation failed with the following error: 0x800106ba'
Row 'a healthy runner reads as before' '' 'Running' 'real-time=True exclusions=0 tamper=False' -Waited 0
Row 'two failures, then an answer: the state is read' $gone 'Running' 'real-time=True*' -Failing 2 -Waited 20
Row 'a service that never answers is named after 6 reads' $gone 'Stopped' 'NO DEFENDER (WinDefend is Stopped, error 0x800106ba)*NOT part of this leg' -Waited 50
Row 'a runner without the service is named at once' 'no such provider' '' 'NO DEFENDER (this runner has no WinDefend service)*' -Waited 0
Row 'another error still stops the step' 'Access is denied' 'Running' 'THROWN'
Write-Output "RESULT defender-state $pass/$total"
if ($pass -ne $total) { exit 1 }
