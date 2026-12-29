#!/usr/bin/env bash
# Publishes the wkhush prerelease for a tag that has no release yet. An existing release is never touched.
# usage: publish.sh TAG DIST_DIR new|pushed   ("new": the tag must not exist, it is made at GITHUB_SHA; "pushed": it does)
#        publish.sh                           (no argument: self-test with a stand-in gh, publishes nothing)
set -eu
if [ $# -eq 0 ]; then
    d=$(mktemp -d); trap 'rm -rf "$d"' EXIT
    mkdir "$d/bin" "$d/dist"; echo x > "$d/dist/a.tar.gz"
    cat > "$d/bin/gh" <<'S'
#!/bin/sh
[ -z "${STUB_DOWN:-}" ] || exit 1
case "$*" in
    "release create"*) echo "$*" >> "$STUB_LOG" ;;
    *matching-refs*) echo "${STUB_REF:-}" ;;
    *releases*) echo "${STUB_RELEASE:-}" ;;
esac
S
    chmod +x "$d/bin/gh"
    run() { # expect(ok|stop) mode [VAR=value]
        want=$1 mode=$2; shift 2; : > "$d/log"; rm -f "$d/dist/SHA256SUMS"; got=ok
        env PATH="$d/bin:$PATH" STUB_LOG="$d/log" GITHUB_REPOSITORY=o/r GITHUB_SHA=abc "$@" \
            bash "$0" wkhush-v1.2.3 "$d/dist" "$mode" > /dev/null 2>&1 || got=stop
        [ "$got" = "$want" ] || { echo "FAIL: $mode $* gave $got, not $want"; exit 1; }
        [ "$want" = ok ] || [ ! -s "$d/log" ] || { echo "FAIL: $mode $* stopped but called release create"; exit 1; }
    }
    run ok new
    grep -q -- '--prerelease --latest=false' "$d/log" && grep -q -- '--target abc' "$d/log" && grep -q SHA256SUMS "$d/log" \
        || { echo "FAIL: new release arguments: $(cat "$d/log")"; exit 1; }
    grep -qF "$(head -1 "$(dirname "$0")/RELEASE_NOTES")" "$d/log" || { echo "FAIL: the version's notes are not in the release"; exit 1; }
    run stop new STUB_REF=refs/tags/wkhush-v1.2.3
    run stop new STUB_RELEASE=wkhush-v1.2.3
    run stop new STUB_DOWN=1
    run ok new STUB_REF=refs/tags/wkhush-v1.2.30
    run ok pushed STUB_REF=refs/tags/wkhush-v1.2.3
    grep -q -- '--verify-tag' "$d/log" || { echo "FAIL: a pushed tag is not verified"; exit 1; }
    run stop pushed STUB_RELEASE=wkhush-v1.2.3
    echo "PASS: a release is made once, as a prerelease that is not latest; an existing one is left alone"
    exit 0
fi
tag=$1 dist=$2 mode=$3 repo=$GITHUB_REPOSITORY
case "$mode" in new|pushed) ;; *) echo "STOP: unknown mode '$mode'"; exit 1 ;; esac
# the lines of this version, from RELEASE_NOTES beside this script
notes="Experimental wkhush command line. Check SHA256SUMS before use.
$(cat "$(dirname "$0")/RELEASE_NOTES")"
# plain assignments: a failed lookup stops the script, it is never read as "not there"
releases=$(gh api --paginate "repos/$repo/releases?per_page=100" --jq '.[].tag_name')
if printf '%s\n' "$releases" | grep -qxF "$tag"; then echo "STOP: a release for $tag exists (a draft counts), left as it is"; exit 1; fi
if [ "$mode" = new ]; then
    refs=$(gh api "repos/$repo/git/matching-refs/tags/$tag" --jq '.[].ref')
    if printf '%s\n' "$refs" | grep -qxF "refs/tags/$tag"; then echo "STOP: the tag $tag exists, nothing published"; exit 1; fi
    at=(--target "$GITHUB_SHA")
else
    at=(--verify-tag)
fi
cd "$dist"
sha256sum -- * > SHA256SUMS
gh release create "$tag" --repo "$repo" "${at[@]}" --prerelease --latest=false \
    --title "wkhush ${tag#wkhush-}" --notes "$notes" -- *
