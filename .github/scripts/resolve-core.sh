#!/usr/bin/env bash
# Resolve the core ref to ONE sha for every build job, and on the hourly cron decide whether to build.
# Cron builds only when WKAppBot main moved past the core sha kih bin/ was last published from
# (recorded as "WKAppBot@<sha>" in the kih bin commit message) AND csharp/ changed between them.
# Env: GH_TOKEN (core read), KIH_TOKEN (kih read), CORE_REPO, CORE_REF, EVENT (github.event_name).
# Writes sha=<40 hex> and build=true|false to $GITHUB_OUTPUT.
set -euo pipefail
# No settings at all = self-test (script-selftest runs every changed script this way): a stand-in gh answers the record
# query, and a stand-in git shows no record in any clone, as a shallow clone of a busy repository does.
selftest() {
  local me tmp sha pass=0 total=0
  me="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"
  tmp="$(mktemp -d)"
  sha=0123456789abcdef0123456789abcdef01234567
  mkdir -p "$tmp/bin"
  cat > "$tmp/bin/gh" <<FAKE
#!/usr/bin/env bash
[ "\$FAKE_GH" = ok ] && [ "\$GH_TOKEN" = kih ] || { echo '{"message":"Not Found"}'; exit 1; }
case "\$2" in
  "repos/kiexpert/wkappbot-kih/commits?path=bin/MANIFEST.md&"*)
    printf 'bin: a later change with no record\nbin: platform binaries from WKAppBot@$sha\n' ;;
  *) exit 1 ;;
esac
FAKE
  printf '#!/usr/bin/env bash\n[ "$1" = clone ] && mkdir -p "${@: -1}"\nexit 0\n' > "$tmp/bin/git"
  chmod +x "$tmp/bin/gh" "$tmp/bin/git"
  row() {  # row NAME FAKE_GH EVENT WANT_BUILD
    local got
    total=$((total + 1))
    got="$(env -u GITHUB_OUTPUT PATH="$tmp/bin:$PATH" FAKE_GH="$2" GH_TOKEN=core KIH_TOKEN=kih CORE_REPO=o/core \
      CORE_REF="$sha" EVENT="$3" bash "$me" 2>&1 | grep -m1 '^build=')"
    if [ "$got" = "build=$4" ]; then pass=$((pass + 1)); echo "PASS $1"; else echo "FAIL $1 -- got '$got'"; fi
  }
  row "record found: the hourly run does not build" ok schedule false
  row "record unreadable: the hourly run builds" down schedule true
  row "a push builds whatever the record says" ok push true
  rm -rf "$tmp"
  echo "RESULT resolve-core $pass/$total"
  [ "$pass" = "$total" ]
}
if [ -z "${CORE_REPO:-}${CORE_REF:-}${EVENT:-}" ]; then
  selftest
  exit
fi
: "${GH_TOKEN:?WKAPPBOT_CORE_PAT secret is not set}"
: "${CORE_REPO:?CORE_REPO not set}"
ref="${CORE_REF:-main}"
out() { echo "$1"; [ -n "${GITHUB_OUTPUT:-}" ] && echo "$1" >> "$GITHUB_OUTPUT"; return 0; }
core_url="https://x-access-token:${GH_TOKEN}@github.com/${CORE_REPO}.git"
# Work outside the checkout: actions/checkout leaves an http extraheader (GITHUB_TOKEN) in its repo
# config, which would override the core token and make the private repo look "not found".
cd "$(mktemp -d)"

if [[ "$ref" =~ ^[0-9a-f]{40}$ ]]; then
  sha="$ref"
else
  sha="$(git ls-remote "$core_url" "refs/heads/$ref" "refs/tags/$ref" | head -1 | cut -f1)"
  [ -n "$sha" ] || { echo "::error::core ref '$ref' not found in $CORE_REPO"; exit 1; }
fi
out "sha=$sha"

if [ "${EVENT:-}" != schedule ]; then
  out "build=true"
  exit 0
fi

# Cron fallback: compare with the core sha kih bin/ was last published from.
last=""
# Asked from the API, which follows the path through the whole history: a shallow clone lost the record once kih had
# moved more than its depth past the last publish, and every hourly run then built everything again.
if [ -n "${KIH_TOKEN:-}" ]; then
  last="$(GH_TOKEN="$KIH_TOKEN" gh api "repos/kiexpert/wkappbot-kih/commits?path=bin/MANIFEST.md&per_page=100" --jq '.[].commit.message' \
          | grep -oE 'WKAppBot@[0-9a-f]{40}' | head -1 | cut -d@ -f2 || true)"
fi
echo "core main: $sha; kih bin/ last published from: ${last:-unknown}"
if [ "$last" = "$sha" ]; then
  echo "kih bin/ is current -- nothing to build"
  out "build=false"
  exit 0
fi
if [ -n "$last" ]; then
  git clone --quiet --filter=blob:none --no-checkout "$core_url" core-log
  if git -C core-log cat-file -e "$last^{commit}" 2>/dev/null && git -C core-log diff --quiet --no-renames "$last" "$sha" -- csharp/; then
    echo "core moved but csharp/ is unchanged since $last -- nothing to build"
    out "build=false"
    exit 0
  fi
fi
out "build=true"
