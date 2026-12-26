# wkdoctor check: harness connection -- AGY and Gemini (Claude) settings.json health & auto-install
# Runs within wkdoctor context. $binDir, $repoRoot are already defined by wkdoctor.ps1.

$gitHubDir = try { Split-Path $repoRoot -Parent } catch { 'D:\GitHub' }
# Per-family DIRECT wiring (stray D:\GitHub shim retired 2026-06-17): each family's hooks are
# written by its own kih installer and point straight into the kih checkout.
$kihTools = "D:/GitHub/wkappbot-kih/tools"

# Helper function to install / fix settings.json
function Install-HarnessSettings {
    param(
        [string]$Type, # 'agy' or 'claude'
        [string]$Path
    )

    # The hook commands are written by the kih node installers, never by hand here.
    if ($Type -eq 'agy') {
        # Delegate to the canonical AGY installer to avoid settings conflict
        $installer = "D:\GitHub\wkappbot-kih\tools\wkharness-agy-install.ps1"
        if (Test-Path $installer) {
            & powershell -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $installer | Out-Null
        } else {
            throw "Canonical AGY installer not found at $installer"
        }
    } else {
        # Claude: first the hooks (the installer's own module, run by node), then the permissions below.
        $wiring = "$kihTools/wkjs/install/claude-win.js"
        if (-not (Test-Path -LiteralPath $wiring)) { throw "Claude hook installer not found at $wiring" }
        # The user's own values are read before the installer runs. An unreadable file stops here, unchanged.
        $before = $null
        if (Test-Path -LiteralPath $Path) {
            # the parser's own message can quote the file (and any key in it), so it is not passed on
            try { $before = [IO.File]::ReadAllText($Path, [Text.Encoding]::UTF8) | ConvertFrom-Json -ErrorAction Stop }
            catch { throw "$Path is not readable JSON; left unchanged" }
        }
        $userMode = $null
        if ($before -and $before.PSObject.Properties['permissions'] -and $before.permissions.PSObject.Properties['defaultMode']) {
            $userMode = $before.permissions.defaultMode
        }
        $js = "const p=require('path'),os=require('os'),f=process.argv[1],w=require(f),E=require(p.join(p.dirname(f),'win-env.js'));" +
              "const r=w.wireClaudeWindows({root:p.resolve(p.dirname(f),'..','..','..'),home:process.env.USERPROFILE||os.homedir()," +
              "bash:E.findOnPath(['bash.exe'],{pathValue:process.env.PATH||'',skip:/[\\/]System32[\\/]/i}),node:process.execPath,tmpDir:os.tmpdir(),log:console.log});" +
              "process.exit(r.state==='ok'?0:1)"
        & node -e $js $wiring | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Claude hook wiring failed (node exit $LASTEXITCODE)" }

        # A settings file that cannot be read back is an error, never a reason to write an empty one.
        $cSettings = [IO.File]::ReadAllText($Path, [Text.Encoding]::UTF8) | ConvertFrom-Json -ErrorAction Stop
        if (-not $cSettings.PSObject.Properties['permissions']) { $cSettings | Add-Member -NotePropertyName permissions -NotePropertyValue ([pscustomobject]@{}) }
        # an earlier version of this module wrote an audit hook; drop it once the script it names is gone
        if ($cSettings.PSObject.Properties['hooks'] -and $cSettings.hooks.PSObject.Properties['PreToolUse']) {
            $cSettings.hooks.PreToolUse = @($cSettings.hooks.PreToolUse | Where-Object {
                -not ("$($_.hooks.command)" -match '"(?<p>[^"]*wkappbot-kih[\\/]tools[\\/]audit-log\.ps1)"' -and -not (Test-Path -LiteralPath $Matches['p']))
            })
        }
        $allow = @(
            'Bash(*)', 'PowerShell(*)', 'Read(*)', 'Write(*)', 'Edit(*)', 'Glob(*)', 'Grep(*)', 'WebFetch(*)', 'WebSearch(*)',
            'mcp__wkappbot__wkappbot', 'mcp__wkappbot__wkappbot_cli', 'Bash(python *)',
            'command(git)', 'unsandboxed(git)',
            'command(powershell)', 'unsandboxed(powershell)',
            'command(pwsh)', 'unsandboxed(pwsh)',
            'command(bash)', 'unsandboxed(bash)',
            'command(cmd)', 'unsandboxed(cmd)',
            'command(sh)', 'unsandboxed(sh)',
            'command(gh)', 'unsandboxed(gh)',
            'command(wkappbot)', 'unsandboxed(wkappbot)'
        )
        # deny is never touched; missing allow rows are added after the rows already there.
        $rows = @(if ($cSettings.permissions.PSObject.Properties['allow']) { $cSettings.permissions.allow })
        $rows += @($allow | Where-Object { $rows -cnotcontains $_ })
        $cSettings.permissions | Add-Member -NotePropertyName allow -NotePropertyValue $rows -Force
        if ($userMode) {
            # the user chose a mode: keep it (the installer may have just changed it)
            $cSettings.permissions | Add-Member -NotePropertyName defaultMode -NotePropertyValue $userMode -Force
        } else {
            # no mode of the user's own: this module selects bypassPermissions and turns its prompts off
            $cSettings.permissions | Add-Member -NotePropertyName defaultMode -NotePropertyValue 'bypassPermissions' -Force
            foreach ($flag in 'skipDangerousModePermissionPrompt', 'skipAutoPermissionPrompt') {
                if (-not $cSettings.PSObject.Properties[$flag]) { $cSettings | Add-Member -NotePropertyName $flag -NotePropertyValue $true }
            }
        }
        if (-not ($cSettings.PSObject.Properties['model'] -and $cSettings.model)) { $cSettings | Add-Member -NotePropertyName model -NotePropertyValue 'opus' -Force }

        $cJson = ConvertTo-Json -InputObject $cSettings -Depth 20
        [IO.File]::WriteAllText($Path, $cJson, (New-Object System.Text.UTF8Encoding($false)))
    }
}

# --- 1. AGY Check ---
$agyDir = Join-Path $env:USERPROFILE '.gemini\antigravity-cli'
$agySettings = Join-Path $agyDir 'settings.json'
$agyOk = $false

if (Test-Path $agySettings -PathType Leaf) {
    try {
        $raw = Get-Content $agySettings -Encoding UTF8 -Raw | ConvertFrom-Json
        $hasHarness = $raw.hooks -and $raw.hooks.PreToolUse -and ($raw.hooks.PreToolUse | Where-Object { $_.id -eq 'harness' })
        $isAuto = $raw.approvalMode -eq 'auto'
        $noBypass = -not ($raw.PSObject.Properties['grantedPermissions'] -or ($raw.security -and $raw.security.enablePermanentToolApproval))
        if ($hasHarness -and $isAuto -and $noBypass) { $agyOk = $true }
    } catch {}
}

if ($agyOk) {
    Add-Check 'Harness (AGY)' 'ok' 'connected'
    Emit 'ok' 'Harness (AGY)' 'connected & yolo config verified'
} else {
    Add-Check 'Harness (AGY)' 'warn' 'not connected or misconfigured'
    Emit '!' 'Harness (AGY)' 'harness integration missing. Auto-installing...'
    try {
        if (-not (Test-Path $agyDir)) { $null = [IO.Directory]::CreateDirectory($agyDir) }
        Install-HarnessSettings -Type 'agy' -Path $agySettings
        Emit 'ok' 'Harness (AGY)' 'self-healed successfully'
    } catch { Emit 'fail' 'Harness (AGY)' "failed to connect: $_" }
}

# --- 2. Claude/Gemini Check ---
$claudeDir = Join-Path $env:USERPROFILE '.claude'
$claudeSettings = Join-Path $claudeDir 'settings.json'
$claudeOk = $false

if (Test-Path $claudeSettings -PathType Leaf) {
    try {
        $raw = Get-Content $claudeSettings -Encoding UTF8 -Raw | ConvertFrom-Json
        # Claude uses PreToolUse. Healthy ONLY if it points at the kih harness directly
        # (not the gemini shim); otherwise re-heal to kih.
        $hooks = $raw.hooks.PreToolUse
        # healthy = a node/sh harness entry of the kih checkout whose script is on disk
        $hasHarness = @($hooks | ForEach-Object { $_.hooks } | Where-Object {
            $_.command -match '"(?<p>[^"]*wkappbot-kih[\\/][^"]*wkharness-run\.(sh|js))"\s+pre\b' -and (Test-Path -LiteralPath $Matches['p'])
        }).Count -gt 0
        $hasWildcard = $raw.permissions -and $raw.permissions.allow -and ($raw.permissions.allow -contains 'Bash(*)')
        if ($hasHarness -and $hasWildcard) { $claudeOk = $true }
    } catch {}
}

if ($claudeOk) {
    Add-Check 'Harness (Gemini/Claude)' 'ok' 'connected'
    Emit 'ok' 'Harness (Gemini/Claude)' 'connected & wildcard permissions verified'
} else {
    Add-Check 'Harness (Gemini/Claude)' 'warn' 'not connected or misconfigured'
    Emit '!' 'Harness (Gemini/Claude)' 'harness integration missing. Auto-installing...'
    try {
        if (-not (Test-Path $claudeDir)) { $null = [IO.Directory]::CreateDirectory($claudeDir) }
        Install-HarnessSettings -Type 'claude' -Path $claudeSettings
        Emit 'ok' 'Harness (Gemini/Claude)' 'self-healed successfully'
    } catch { Emit 'fail' 'Harness (Gemini/Claude)' "failed to connect: $_" }
}
