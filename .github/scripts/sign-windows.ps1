# Authenticode signing of the Windows release files (platform-release.yml, job sign-windows).
# Run book: docs/windows-code-signing.md
#
#   sign-windows.ps1 -Dir out                sign what we built in out/, then verify
#   sign-windows.ps1 -Dir bin -VerifyOnly    verify only; a missing or bad signature throws
#
# The switch is $env:WINDOWS_SIGN_PROVIDER:
#   ''                 nothing is signed, one notice line, success
#   artifact-signing   Microsoft Artifact Signing (Trusted Signing); azure/login (OIDC) must have run
#   esigner            SSL.com eSigner through the Cloud Key Adapter
#   selftest           throwaway self-signed certificate, made and removed by this run; refused on main and tags
# Any other value, or any failure with a provider set, throws: the release stops.
# Third-party files keep their own signatures. No key, account name or directory is printed.
param([Parameter(Mandatory)][string]$Dir, [switch]$VerifyOnly)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
Set-StrictMode -Version 3

$description = 'WKAppBot'
$productUrl = 'https://github.com/kiexpert/wkappbot-sdk'
$provider = "$env:WINDOWS_SIGN_PROVIDER".Trim()

if (-not $VerifyOnly -and -not $provider) {
    Write-Host '::notice::Windows files are UNSIGNED: no signing provider for this run (repository variable WINDOWS_SIGN_PROVIDER; main and release tags only).'
    exit 0
}

# What we built: the three programs must be there; a loose DLL of ours is signed too (none ships today, the
# core's own assemblies sit inside its single-file bundle and are covered by the signature of that file).
$files = @(foreach ($name in 'wkappbot.exe', 'wkappbot-core.exe', 'wksh.exe') {
        $path = Join-Path $Dir $name
        if (-not (Test-Path $path -PathType Leaf)) { throw "file to sign is missing: $name" }
        (Resolve-Path $path).Path
    })
$files += @(Get-ChildItem $Dir -Filter *.dll -File | Where-Object Name -Match '^wkappbot' | ForEach-Object FullName)

function Test-Signatures {
    foreach ($file in $files) {
        $name = Split-Path $file -Leaf
        $signature = Get-AuthenticodeSignature -LiteralPath $file
        if ($signature.Status -ne 'Valid') { throw "$name : signature status is $($signature.Status), want Valid" }
        if (-not $signature.TimeStamperCertificate) { throw "$name : the signature has no timestamp" }
        Write-Host "$name : Valid, timestamped, sha256=$((Get-FileHash -LiteralPath $file).Hash.ToLower())"
    }
}
if ($VerifyOnly) { Test-Signatures; exit 0 }

function Get-Env([string]$name) {
    $value = [Environment]::GetEnvironmentVariable($name)
    if (-not $value) { throw "provider '$provider' needs $name, which is empty (environment release-signing)" }
    $value
}

# A download is used only when its bytes are the pinned ones.
function Get-Pinned([string]$url, [string]$sha256, [string]$out) {
    Invoke-WebRequest -Uri $url -OutFile $out
    if ((Get-FileHash $out).Hash -ne $sha256) { throw "download does not match its pinned sha256: $(Split-Path $out -Leaf)" }
}

$signtool = Get-ChildItem "${env:ProgramFiles(x86)}\Windows Kits\10\bin\10.*\x64\signtool.exe" |
    Sort-Object { [version]$_.Directory.Parent.Name } | Select-Object -Last 1
if (-not $signtool) { throw 'signtool.exe not found on the runner' }

$work = Join-Path ([IO.Path]::GetTempPath()) "sign-$([guid]::NewGuid().ToString('N'))"
New-Item -ItemType Directory $work | Out-Null
$cleanup = @()
try {
    switch ($provider) {
        'artifact-signing' {
            $metadata = @{
                Endpoint               = Get-Env 'ARTIFACT_SIGNING_ENDPOINT'
                CodeSigningAccountName = Get-Env 'ARTIFACT_SIGNING_ACCOUNT'
                CertificateProfileName = Get-Env 'ARTIFACT_SIGNING_PROFILE'
                # only the azure/login (OIDC) session of this job
                ExcludeCredentials     = @('EnvironmentCredential', 'WorkloadIdentityCredential', 'ManagedIdentityCredential',
                    'SharedTokenCacheCredential', 'VisualStudioCredential', 'VisualStudioCodeCredential',
                    'AzurePowerShellCredential', 'AzureDeveloperCliCredential', 'InteractiveBrowserCredential')
            }
            $metadata | ConvertTo-Json | Set-Content "$work\metadata.json" -Encoding ascii
            Get-Pinned 'https://api.nuget.org/v3-flatcontainer/microsoft.artifactsigning.client/1.0.151/microsoft.artifactsigning.client.1.0.151.nupkg' `
                '35375a4bc4e1102da729fc3d8d9925f774c3baae6b8b7ff6398d948ca9ab0d8a' "$work\client.zip"
            Expand-Archive "$work\client.zip" "$work\client"
            $selector = @('/dlib', "$work\client\bin\x64\Azure.CodeSigning.Dlib.dll", '/dmdf', "$work\metadata.json")
            $timestamp = 'http://timestamp.acs.microsoft.com'
        }
        'esigner' {
            $user = Get-Env 'ESIGNER_USERNAME'; $pass = Get-Env 'ESIGNER_PASSWORD'; $totp = Get-Env 'ESIGNER_TOTP_SECRET'
            Get-Pinned 'https://www.ssl.com/download/ssl-com-esigner-cka-1-0-3' `
                '5dee1dfae67f76cdbd6e7be82ec8d022ffce72ef79e67b16a406a52cae12094f' "$work\cka.zip"
            Expand-Archive "$work\cka.zip" "$work\cka"
            $setup = (Get-ChildItem "$work\cka" -Filter *.exe | Select-Object -First 1).FullName
            Start-Process $setup -ArgumentList '/CURRENTUSER', '/VERYSILENT', '/SUPPRESSMSGBOXES', "/DIR=`"$work\tool`"" -Wait
            $cka = "$work\tool\eSignerCKATool.exe"
            if (-not (Test-Path $cka)) { throw 'the eSigner Cloud Key Adapter did not install' }
            $cleanup += { & $cka unload *> $null }
            # output is dropped on purpose: it can name the account
            & $cka config -mode product -user $user -pass $pass -totp $totp -key "$work\master.key" -r *> $null
            if ($LASTEXITCODE) { throw "eSigner config failed (rc=$LASTEXITCODE)" }
            & $cka unload *> $null
            & $cka load *> $null
            if ($LASTEXITCODE) { throw "eSigner load failed (rc=$LASTEXITCODE)" }
            $certs = @(Get-ChildItem Cert:\CurrentUser\My -CodeSigningCert)
            if ($certs.Count -ne 1) { throw "want exactly one code signing certificate from eSigner, found $($certs.Count)" }
            $selector = @('/sha1', $certs[0].Thumbprint)
            $timestamp = 'http://ts.ssl.com'
        }
        'selftest' {
            if ($env:GITHUB_REF -eq 'refs/heads/main' -or "$env:GITHUB_REF".StartsWith('refs/tags/')) {
                throw 'selftest signing is refused on main and on tags: it would ship a throwaway signature'
            }
            $cert = New-SelfSignedCertificate -Type CodeSigningCert -Subject 'CN=THROWAWAY signing dry run' `
                -CertStoreLocation Cert:\CurrentUser\My -KeyExportPolicy NonExportable -NotAfter (Get-Date).AddDays(1)
            $thumb = $cert.Thumbprint
            $cleanup += { Remove-Item "Cert:\CurrentUser\My\$thumb", "Cert:\LocalMachine\Root\$thumb" -ErrorAction SilentlyContinue }
            # trust it on this runner only (public part), so Get-AuthenticodeSignature can say Valid
            Export-Certificate -Cert $cert -FilePath "$work\public.cer" | Out-Null
            Import-Certificate -FilePath "$work\public.cer" -CertStoreLocation Cert:\LocalMachine\Root | Out-Null
            $selector = @('/sha1', $thumb)
            $timestamp = 'http://timestamp.acs.microsoft.com'
        }
        default { throw "unknown WINDOWS_SIGN_PROVIDER '$provider' (artifact-signing or esigner)" }
    }

    foreach ($file in $files) {
        $output = & $signtool.FullName sign /fd SHA256 /tr $timestamp /td SHA256 /d $description /du $productUrl @selector $file 2>&1
        if ($LASTEXITCODE) {
            $output | ForEach-Object { Write-Host ("$_" -replace '[A-Za-z]:\\[^:"]*\\', '') }
            throw "signtool failed on $(Split-Path $file -Leaf) (rc=$LASTEXITCODE)"
        }
    }
    Test-Signatures
    if ($env:GITHUB_OUTPUT) { 'signed=true' | Add-Content $env:GITHUB_OUTPUT }
}
finally {
    foreach ($step in $cleanup) { try { & $step } catch { Write-Host '::warning::signing cleanup step failed' } }
    Remove-Item $work -Recurse -Force -ErrorAction SilentlyContinue
}
