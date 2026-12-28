#!/usr/bin/env bash
# Measure one antivirus state: remove our install folder, time `install --shell`, then time the starts.
# usage: company-defender-run.sh "<state label>"   (throwaway CI runner only: it stops every wkappbot process)
set -u
# Script self-test (no inputs at all): syntax only. This script stops processes, so nothing below may run.
if [ $# -eq 0 ] && [ -z "${RELEASE_TAG:-}${QA_DIR:-}" ]; then
  bash -n "$0" && node --check "$(dirname "$0")/company-defender-measure.js" || exit 1
  echo "self-test OK: syntax only (no release given, nothing run)"; exit 0
fi
export PATH="$HOME/.local/bin:$PATH"
: "${RELEASE_TAG:?}" "${QA_DIR:?}"
export WK_BIN_BASE="https://github.com/kiexpert/wkappbot-sdk/releases/download/$RELEASE_TAG"
core="$HOME/.local/share/wkappbot"
"$core/wkappbot.exe" eye stop > /dev/null 2>&1
for p in wkappbot-core.exe wkappbot.exe wksh.exe; do taskkill //F //IM "$p" > /dev/null 2>&1; done
sleep 3; rm -rf "$core"
t0=$(date +%s%3N); wkappbot-code.cmd install --shell > "$QA_DIR/install.log" 2>&1 < /dev/null; rc=$?; t1=$(date +%s%3N)
secs=$(awk "BEGIN{printf \"%.1f\", ($t1-$t0)/1000}")
echo "install --shell rc=$rc ${secs}s"
"$core/wkappbot.exe" eye tick > /dev/null 2>&1
for i in $(seq 1 30); do pwsh -NoProfile -Command "if ([IO.Directory]::GetFiles('\\\\.\\pipe\\') -match 'WKAppBotCmdPipe') { exit 0 } else { exit 1 }" && break; sleep 1; done
node scripts/qa/company-defender-measure.js "$1" "$QA_DIR/defender.json" "$secs (rc $rc)"
