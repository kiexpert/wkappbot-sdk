#!/usr/bin/env bash
# Publishes packed core tgz files to npm, tolerating ONLY an npm spam-detection 403 on an OPTIONAL
# core package (prints a loud WARN, keeps going) -- any other publish failure still fails hard, and
# the main CLI tgz is published by a SEPARATE, non-tolerant `npm publish` call the caller makes
# itself, so a 403 there is never tolerated (spokesman seat 1129, 2026-11-29: "a 403 on the CLI
# itself still fails" after wkappbot-core-win32-x64 was refused for "spam detection" while the
# CLI's own win32-core-missing fallback was proven to still give Windows a working install).
#
# Usage:
#   npm-core-publish-tolerant.sh <core-tgz-dir>   (real use: one npm publish per *.tgz in the dir)
#   npm-core-publish-tolerant.sh --selftest       (pure fixtures, a stubbed npm, no network/secrets)
set -u

publish_core_tgz() {
  # $1 = tgz path. Returns 0 unless the failure is NOT a recognized spam-detection 403.
  local c="$1" cn out rc
  cn="$(tar -xzOf "$c" package/package.json | node -p 'const j=JSON.parse(require("fs").readFileSync(0,"utf8")); j.name+"@"+j.version')"
  if npm view "$cn" version >/dev/null 2>&1; then
    echo "skipped $cn (already on the registry)"
    return 0
  fi
  out="$(npm publish "$c" --access public --provenance 2>&1)"; rc=$?
  echo "$out"
  if [ "$rc" = 0 ]; then
    for i in $(seq 1 "${NPM_VIEW_RETRIES:-30}"); do npm view "$cn" version --prefer-online >/dev/null 2>&1 && break; sleep "${NPM_VIEW_SLEEP:-20}"; done
    npm view "$cn" version --prefer-online >/dev/null || { echo "ERROR: $cn is not on the registry after a reported-success publish"; return 1; }
    echo "published $cn"
    return 0
  fi
  if printf '%s' "$out" | grep -qi 'spam detection'; then
    echo "WARN: $cn publish REFUSED by npm (403 spam-detection) -- OPTIONAL core package, continuing without it. Retry on a later scheduled run."
    return 0
  fi
  echo "ERROR: $cn publish failed (rc=$rc), not a recognized spam-detection 403"
  return 1
}

main() {
  local dir="$1" rc=0
  for c in "$dir"/*.tgz; do
    [ -f "$c" ] || continue
    publish_core_tgz "$c" || rc=1
  done
  return $rc
}

selftest() {
  local tmp ok=1 out rc1 rc2 c1a c1b c1c
  tmp="$(mktemp -d)"; trap 'rm -rf "${tmp:-}"' EXIT

  mkdir -p "$tmp/pkg-ok/package" "$tmp/pkg-403/package" "$tmp/pkg-cli/package"
  printf '{"name":"wkappbot-core-ok","version":"1.0.1"}' > "$tmp/pkg-ok/package/package.json"
  printf '{"name":"wkappbot-core-403","version":"1.0.1"}' > "$tmp/pkg-403/package/package.json"
  printf '{"name":"wkappbot-code","version":"1.0.1"}' > "$tmp/pkg-cli/package/package.json"
  ( cd "$tmp/pkg-ok" && tar -czf "$tmp/wkappbot-core-ok-1.0.1.tgz" package )
  ( cd "$tmp/pkg-403" && tar -czf "$tmp/wkappbot-core-403-1.0.1.tgz" package )
  ( cd "$tmp/pkg-cli" && tar -czf "$tmp/wkappbot-code-1.0.1.tgz" package )
  mkdir -p "$tmp/core" && mv "$tmp/wkappbot-core-ok-1.0.1.tgz" "$tmp/wkappbot-core-403-1.0.1.tgz" "$tmp/core/"

  # Stub npm: view = "not on the registry" (rc 1); publish of a *-403-* or wkappbot-code tgz = a real
  # npm spam-detection 403 (same error text npm actually printed in run 46230064209); anything else
  # publishes fine.
  mkdir -p "$tmp/bin"
  cat > "$tmp/bin/npm" <<'NPMSTUB'
#!/usr/bin/env bash
if [ "$1" = view ]; then
  # Pre-publish check (no --prefer-online): always "not yet on the registry". Post-publish
  # confirmation (--prefer-online): "now visible", simulating registry propagation.
  case "$*" in *--prefer-online*) exit 0 ;; *) exit 1 ;; esac
fi
if [ "$1" = publish ]; then
  case "$2" in
    *-403-*|*wkappbot-code-*)
      echo "npm error code E403"
      echo "npm error 403 403 Forbidden - PUT https://registry.npmjs.org/x - Package name triggered spam detection; if you believe this is in error, please contact support at https://npmjs.com/support"
      exit 1 ;;
    *) exit 0 ;;
  esac
fi
exit 1
NPMSTUB
  chmod +x "$tmp/bin/npm"
  export PATH="$tmp/bin:$PATH"

  # Case 1: one core package 403s (spam-detection) -- must be tolerated (rc 0), reported loudly, and
  # must not stop the OTHER core package from publishing.
  out="$(NPM_VIEW_RETRIES=1 NPM_VIEW_SLEEP=0 main "$tmp/core" 2>&1)"; rc1=$?
  c1a=0; [ "$rc1" = 0 ] && c1a=1
  c1b=0; printf '%s' "$out" | grep -qi 'spam detection' && c1b=1
  c1c=0; printf '%s' "$out" | grep -q 'published wkappbot-core-ok@1.0.1' && c1c=1
  echo "selftest(npm-core-publish): tolerated 403 case rc=0 -> $([ "$c1a" = 1 ] && echo PASS || echo FAIL)"
  echo "selftest(npm-core-publish): 403 is reported, not silent -> $([ "$c1b" = 1 ] && echo PASS || echo FAIL)"
  echo "selftest(npm-core-publish): the OTHER core package still published -> $([ "$c1c" = 1 ] && echo PASS || echo FAIL)"
  [ "$c1a" = 1 ] && [ "$c1b" = 1 ] && [ "$c1c" = 1 ] || ok=0

  # Case 2: the CLI tgz is published by a SEPARATE, non-tolerant call -- exactly how
  # npm-publish-wkappbot-code.yml makes it (plain `npm publish "$TGZ"` under set -eu) -- a 403 there
  # must still fail, with no special-casing at all.
  ( set -eu; npm publish "$tmp/wkappbot-code-1.0.1.tgz" --access public --provenance >/dev/null 2>&1 )
  rc2=$?
  echo "selftest(npm-core-publish): CLI publish 403 still fails (rc!=0) -> $([ "$rc2" != 0 ] && echo PASS || echo FAIL)"
  [ "$rc2" != 0 ] || ok=0

  if [ "$ok" = 1 ]; then echo "selftest(npm-core-publish): ALL PASS"; return 0; fi
  echo "selftest(npm-core-publish): FAIL"; return 1
}

if [ "${1:-}" = --selftest ]; then
  selftest
  exit $?
fi
main "$1"
