#!/usr/bin/env bash
set -euo pipefail
[[ $# == 1 && "${GITHUB_REPOSITORY:-}" == kiexpert/wkappbot-sdk && -n "${GITHUB_TOKEN:-}" ]] || { echo 'Usage: checked same-repository Actions only, output original.sqlite' >&2; exit 2; }
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
base=https://api.github.com/repos/kiexpert/wkappbot-sdk/actions/artifacts/17868302305
# curl drops Authorization when following cross-host redirects (no --location-trusted).
curl --proto '=https' --proto-redir '=https' --tlsv1.2 --fail --silent --show-error --retry 2 --max-time 60 -H "Authorization: Bearer $GITHUB_TOKEN" -H 'Accept: application/vnd.github+json' -H 'X-GitHub-Api-Version: 2022-11-28' "$base" -o "$work/meta.json"
# Verify run/head/expiry before downloading the securely redirected archive.
python3 - "$work/meta.json" <<'PY'
import json,sys,original_artifact as a
a.verify_metadata(json.load(open(sys.argv[1])))
PY
curl --proto '=https' --proto-redir '=https' --tlsv1.2 --fail --silent --show-error --location --retry 2 --max-time 120 -H "Authorization: Bearer $GITHUB_TOKEN" -H 'Accept: application/vnd.github+json' -H 'X-GitHub-Api-Version: 2022-11-28' "$base/zip" -o "$work/archive.zip"
python3 original_artifact.py --metadata "$work/meta.json" --archive "$work/archive.zip" --output "$1"
