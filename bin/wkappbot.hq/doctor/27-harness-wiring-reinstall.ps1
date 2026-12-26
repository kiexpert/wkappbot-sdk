# wkdoctor check: harness-wiring -- verify ~/.claude/settings.json BeforeTool/PreToolUse/PostToolUse hooks
# are wired to the wkappbot harness, and that every script those hooks name is on disk.
#
# AUTO-FIX is GUARDED behind $env:WKDOCTOR_FIX_WIRING -eq '1' and is NOT run by default.

try {
    $settingsPath = Join-Path $env:USERPROFILE '.claude\settings.json'
    if (-not (Test-Path -LiteralPath $settingsPath -PathType Leaf)) {
        Add-Check 'harness-wiring' 'ok' 'n/a (settings.json not found)'
        Emit 'ok' 'harness-wiring' 'n/a (settings.json not found)'
    } else {
        # Wired = the event has a harness hook (node/sh entry, or a ps1 of an older install) and every
        # script it names by drive path exists. A hook on a deleted script gates nothing.
        $prePattern  = 'wkharness-(run\.(sh|js)|lite\.sh)"?\s+pre\b|lite-pre\.js|wkharness(-claude)?(-main)?\.ps1'
        $postPattern = 'wkharness-(run\.(sh|js)|lite\.sh)"?\s+post\b|lite-post\.js|wkharness(-claude)?-post\.ps1'
        function Test-WkEventWired {
            param([string]$Text, [string]$EventName, [string]$Pattern)
            $cfg = $Text | ConvertFrom-Json
            if (-not ($cfg.PSObject.Properties['hooks'] -and $cfg.hooks.PSObject.Properties[$EventName])) { return $false }
            foreach ($group in @($cfg.hooks.$EventName)) {
                if (-not $group.PSObject.Properties['hooks']) { continue }
                foreach ($h in @($group.hooks)) {
                    $line = @(@('command', 'args') | ForEach-Object { if ($h.PSObject.Properties[$_]) { $h.$_ } }) -join ' '
                    if ($line -notmatch $Pattern) { continue }
                    $scripts = [regex]::Matches($line, '"(?<p>[A-Za-z]:[\\/][^"]*?\.(?:ps1|sh|js))"|(?<![\w"])(?<p>[A-Za-z]:[\\/][^\s"]*?\.(?:ps1|sh|js))(?=\s|$)')
                    $gone = @($scripts | Where-Object { -not (Test-Path -LiteralPath $_.Groups['p'].Value -PathType Leaf) })
                    if ($gone.Count -eq 0) { return $true }
                }
            }
            return $false
        }

        $json = Get-Content -LiteralPath $settingsPath -Raw -ErrorAction Stop
        $preWired  = Test-WkEventWired $json 'PreToolUse' $prePattern
        $postWired = Test-WkEventWired $json 'PostToolUse' $postPattern

        if ($preWired -and $postWired) {
            Add-Check 'harness-wiring' 'ok' 'settings.json PreToolUse+PostToolUse hooks wired'
            Emit 'ok' 'harness-wiring' 'settings.json PreToolUse+PostToolUse hooks wired'
        } else {
            $missing = @()
            if (-not $preWired)  { $missing += 'PreToolUse' }
            if (-not $postWired) { $missing += 'PostToolUse' }

            $detail = "harness hooks missing from settings.json or naming a deleted script: $($missing -join ', ')"
            Add-Check 'harness-wiring' 'warn' $detail
            Emit '!' 'harness-wiring' $detail

            $installer = 'D:\GitHub\wkappbot-kih\tools\wkjs\install\cli.js'
            if ($env:WKDOCTOR_FIX_WIRING -ne '1') {
                Emit '!' 'harness-wiring:fix' '[DRY-RUN] set WKDOCTOR_FIX_WIRING=1 to re-run the kih installer (node cli.js windows)'
            } elseif (-not (Test-Path -LiteralPath $installer)) {
                Emit '!' 'harness-wiring:fix' "installer not found: $installer"
            } else {
                try {
                    & node $installer windows *> $null
                    if ($LASTEXITCODE -ne 0) { throw "node cli.js windows exit $LASTEXITCODE" }
                    $json2 = Get-Content -LiteralPath $settingsPath -Raw -ErrorAction Stop
                    $ok1 = Test-WkEventWired $json2 'PreToolUse' $prePattern
                    $ok2 = Test-WkEventWired $json2 'PostToolUse' $postPattern
                    if ($ok1 -and $ok2) {
                        Add-Check 'harness-wiring' 'ok' 'reinstalled -- hooks now wired'
                        Emit 'ok' 'harness-wiring:fixed' 'harness-wiring reinstalled -- hooks now wired'    
                    } else {
                        Emit '!' 'harness-wiring:fix' 'reinstall ran but hooks still missing'
                    }
                } catch {
                    Emit '!' 'harness-wiring:fix' "installer failed: $($_.Exception.Message)"
                }
            }
        }
    }
} catch {
    Add-Check 'harness-wiring' 'ok' "n/a (check error, fail-open): $_"
    Emit 'ok' 'harness-wiring' 'n/a (check error, fail-open)'
}
