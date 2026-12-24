#!/usr/bin/env bash
# Before publish-to-kih.sh commits: every file in DIST must be byte for byte what the release TAG lists in its
# SHA256SUMS. A later run of a released tag rebuilds files the release did not take (release-upload.sh skips);
# kih then gets the release's own file, never the rebuild. Anything that cannot be matched stops the publish.
#   kih-match-release.sh DIST TAG     (DIST: the build artifacts; env GH_TOKEN, GH_REPO or GITHUB_REPOSITORY)
set -euo pipefail

# No arguments = self-test (script-selftest runs every changed script this way), with a stand-in gh.
if [ $# -eq 0 ]; then
  t="$(mktemp -d)"; trap 'rm -rf "$t"' EXIT
  mkdir -p "$t/path" "$t/rel"
  cat > "$t/path/gh" <<'FAKE'
#!/usr/bin/env bash
n=""; d=""; while [ $# -gt 0 ]; do case "$1" in -p) n="$2" ;; -D) d="$2" ;; esac; shift; done
mkdir -p "$d"; cp "$FAKE_REL/$n" "$d/"
FAKE
  chmod +x "$t/path/gh"
  names="wkappbot-linux-x64 wkappbot-osx-arm64 wkappbot-osx-x64 wkappbot.exe"
  for n in $names wkappbot-core.exe; do echo "released $n" > "$t/rel/$n"; done
  xz -c "$t/rel/wkappbot-core.exe" > "$t/rel/wkappbot-core.exe.xz"
  (cd "$t/rel" && sha256sum $names wkappbot-core.exe.xz > SHA256SUMS)
  dist() { rm -rf "$t/dist"; mkdir "$t/dist"; for n in $names wkappbot-core.exe; do cp "$t/rel/$n" "$t/dist/"; done; }
  run() { PATH="$t/path:$PATH" FAKE_REL="$t/rel" GH_REPO=self/test bash "$0" "$t/dist" tag > "$t/log" 2>&1; }
  same() { for n in $names wkappbot-core.exe; do cmp -s "$t/dist/$n" "$t/rel/$n" || return 1; done; }
  bad() { echo "FAIL $1"; cat "$t/log"; exit 1; }
  dist; run && same && ! grep -q rebuild "$t/log" || bad "same files"; echo "ok the build is the release"
  dist; echo rebuilt > "$t/dist/wkappbot.exe"; echo rebuilt > "$t/dist/wkappbot-core.exe"
  run && same && grep -q rebuild "$t/log" || bad "rebuild"; echo "ok a rebuild is replaced by the released files"
  dist; echo damaged > "$t/rel/wkappbot-osx-x64"; echo rebuilt > "$t/dist/wkappbot-osx-x64"
  if run; then bad "release file differs from its sums"; fi; echo "ok a release file that differs from SHA256SUMS stops it"
  dist; sed -i '/ wkappbot-linux-x64$/d' "$t/rel/SHA256SUMS"
  if run; then bad "name not listed"; fi; echo "ok a file the release does not list stops it"
  exit 0
fi

dist="${1:?usage: kih-match-release.sh DIST TAG}"; tag="${2:?TAG}"
repo="${GH_REPO:-$GITHUB_REPOSITORY}"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
sha() { sha256sum "$1" | cut -d' ' -f1; }
get() { gh release download "$tag" --repo "$repo" -p "$1" -D "$work" --clobber; }
get SHA256SUMS
sed -e 's/\r$//' -e 's/ \*/  /' "$work/SHA256SUMS" > "$work/sums"
listed() { awk -v n="$1" '$2==n {print $1; exit}' "$work/sums"; }
released() {  # released NAME -> $work/NAME, verified against SHA256SUMS
  get "$1"
  [ "$(sha "$work/$1")" = "$(listed "$1")" ] || { echo "::error::$tag: $1 does not match its SHA256SUMS line"; exit 1; }
}

for name in wkappbot-linux-x64 wkappbot-osx-arm64 wkappbot-osx-x64 wkappbot.exe wkappbot-core.exe; do
  asset="$name"
  [ "$name" != wkappbot-core.exe ] || [ -z "$(listed "$name.xz")" ] || asset="$name.xz"
  want="$(listed "$asset")"
  [ -n "$want" ] || { echo "::error::$tag: SHA256SUMS does not list $asset: nothing published"; exit 1; }
  if [ "$asset" = "$name" ]; then
    [ "$(sha "$dist/$name")" != "$want" ] || { echo "$name: the release's bytes ($want)"; continue; }
    released "$asset"; cp "$work/$asset" "$dist/$name"
  else
    released "$asset"; xz -dc "$work/$asset" > "$work/$name"
    [ "$(sha "$dist/$name")" != "$(sha "$work/$name")" ] || { echo "$name: the release's bytes ($asset $want)"; continue; }
    cp "$work/$name" "$dist/$name"
  fi
  echo "::notice::$name: this run's build is a rebuild of $tag; publishing the released file instead"
done
