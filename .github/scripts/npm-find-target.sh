#!/usr/bin/env bash
# Find the private package-source repo (by TARGET_HASH, a sha256 prefix; never named) and a token (T1, T2, T3, tried
# in that order) that can reach it. Writes REPO, TOK, PAGES to $GITHUB_ENV; masks both. Moved verbatim from
# npm-publish-wkappbot-code.yml so its pack and publish jobs share one copy.
set -u
slot=0
for t in "$T1" "$T2" "$T3"; do
  slot=$((slot + 1))
  [ -n "$t" ] || continue
  names=""
  # One retry after 10 s. The error line (HTTP status or message, never a token value or a repo name) goes to the log.
  for try in 1 2; do
    err=$(mktemp)
    if names=$(GH_TOKEN="$t" gh repo list kiexpert --visibility private --limit 300 --json nameWithOwner -q '.[].nameWithOwner' 2>"$err"); then
      echo "token slot $slot: gh repo list ok (try $try)"; rm -f "$err"; break
    fi
    echo "token slot $slot: gh repo list failed (try $try): $(grep -oE 'HTTP [0-9]{3}[^[:cntrl:]]{0,80}|rate limit[^[:cntrl:]]{0,60}|Bad credentials|Could not resolve[^[:cntrl:]]{0,40}|timeout[^[:cntrl:]]{0,40}' "$err" | head -2 | tr '\n' ' ')"
    rm -f "$err"; names=""
    [ "$try" = 1 ] && sleep 10
  done
  for n in $names; do
    if [ "$(printf %s "$n" | sha256sum | cut -c1-16)" = "$TARGET_HASH" ]; then
      echo "::add-mask::$n"
      echo "::add-mask::${n#*/}"
      echo "::add-mask::$t"
      { echo "REPO=$n"; echo "TOK=$t"; echo "PAGES=https://${n%%/*}.github.io/${n#*/}"; } >> "$GITHUB_ENV"
      echo "target found"
      exit 0
    fi
  done
done
echo "no token reaches the target repo"; exit 1
