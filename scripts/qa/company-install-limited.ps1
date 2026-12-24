# Runs company-install.sh as a new local user that is NOT an administrator (a scheduled task with that user's own,
# unelevated token). Hosted runners are always elevated, so this is the only way to see a normal user's install.
# The password is generated here, masked, and never printed; the account lives only as long as the runner.
$ErrorActionPreference = 'Stop'
# Script self-test (no release given): check the script this one runs; no account or task is created.
if (-not $env:RELEASE_TAG) {
  bash -n scripts/qa/company-install.sh
  if ($LASTEXITCODE) { exit $LASTEXITCODE }
  Write-Output 'self-test OK: syntax only (no release given, no account created)'
  exit 0
}
$dir = 'C:\wkqa'; New-Item -ItemType Directory -Force -Path $dir | Out-Null
$bytes = New-Object byte[] 18; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
$pw = 'Q7!' + ([Convert]::ToBase64String($bytes) -replace '[+/=]', 'x').Substring(0, 11)
Write-Output "::add-mask::$pw"
$user = 'wkqa'
New-LocalUser -Name $user -Password (ConvertTo-SecureString $pw -AsPlainText -Force) | Out-Null
Add-LocalGroupMember -Group 'Users' -Member $user -ErrorAction SilentlyContinue
$sid = (Get-LocalUser $user).SID.Value
# a new user has no "log on as a batch job" right, which a scheduled task needs
secedit /export /cfg "$dir\rights.inf" /areas USER_RIGHTS | Out-Null
$inf = Get-Content "$dir\rights.inf"
if ($inf -match '^SeBatchLogonRight') { $inf = $inf -replace '^(SeBatchLogonRight\s*=.*)$', "`$1,*$sid" } else { $inf = $inf -replace '^\[Privilege Rights\]$', "[Privilege Rights]`r`nSeBatchLogonRight = *$sid" }
Set-Content -Path "$dir\rights.inf" -Value $inf -Encoding Unicode
secedit /configure /db "$dir\rights.sdb" /cfg "$dir\rights.inf" /areas USER_RIGHTS | Out-Null
Copy-Item scripts/qa/company-install.sh "$dir\company-install.sh"
$node = Split-Path (Get-Command node).Source
$extra = @()
if ($env:PKG_SPEC) {   # an unpublished candidate tarball (npm-candidate-qa.yml): the new user gets a copy
  Copy-Item $env:PKG_SPEC "$dir\pkg.tgz"; $extra += 'set PKG_SPEC=C:/wkqa/pkg.tgz'
  if ($env:PKG_CORE) { Copy-Item $env:PKG_CORE "$dir\core.tgz"; $extra += 'set PKG_CORE=C:/wkqa/core.tgz' }
}
if ($env:OLD_VER) { $extra += "set OLD_VER=$env:OLD_VER" }
$extra = $extra -join "`r`n"
@"
@echo off
set LEG=limited-user
set RELEASE_TAG=$env:RELEASE_TAG
set QA_DIR=C:/wkqa
$extra
set "DEFENDER_STATE=$env:DEFENDER_STATE"
set npm_config_prefix=%USERPROFILE%\npm
set PATH=$node;%USERPROFILE%\npm;C:\Program Files\Git\bin;C:\Program Files\Git\cmd;%PATH%
set HOME=%USERPROFILE%
"C:\Program Files\Git\bin\bash.exe" --noprofile --norc C:/wkqa/company-install.sh > C:\wkqa\log.txt 2>&1
echo %errorlevel% > C:\wkqa\done.txt
"@ | Set-Content -Path "$dir\run.cmd" -Encoding ascii
icacls $dir /grant "${user}:(OI)(CI)F" /T /Q | Out-Null
schtasks /create /tn wkqa /tr "$dir\run.cmd" /sc once /st 23:59 /ru $user /rp $pw /rl limited /f | Out-Null
if ($LASTEXITCODE) { throw "scheduled task not created (rc $LASTEXITCODE)" }
schtasks /run /tn wkqa | Out-Null
$deadline = (Get-Date).AddMinutes(30)
while (-not (Test-Path "$dir\done.txt") -and (Get-Date) -lt $deadline) {
  Start-Sleep 15
  if (-not (Test-Path "$dir\log.txt") -and (Get-Date) -gt $deadline.AddMinutes(-27)) { break }   # the task never started
}
if (Test-Path "$dir\log.txt") { Get-Content "$dir\log.txt" }
if (-not (Test-Path "$dir\done.txt")) {
  schtasks /query /tn wkqa /v /fo list | Select-String 'Last Result|Status' | ForEach-Object { $_.Line }
  Add-Content "$dir\table.txt" 'limited user run|1|0|RED|the task did not finish'
  exit 1
}
exit [int](Get-Content "$dir\done.txt").Trim()
