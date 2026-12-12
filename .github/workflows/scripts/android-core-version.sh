#!/usr/bin/env bash
# One source for the Android core version (it always showed 1.0.0 because the manifest was hard-coded and every build and every
# signed channel manifest read it): now the desktop line + the CI run number (see below). Stamps assets/core/manifest.json in the working tree, so
# the APK build and the signed channel manifest of the same run agree. Needs the full history (checkout fetch-depth: 0).
# Usage: android-core-version.sh [ASSETS_CORE_DIR]   (default: android-appbot/app/src/main/assets/core)
set -eu
dir="${1:-android-appbot/app/src/main/assets/core}"
[ -f "$dir/manifest.json" ] && [ -f "$dir/core.js" ] || { echo "::error::no core manifest.json/core.js in $dir"; exit 1; }
if [ "$(git -C "$dir" rev-parse --is-shallow-repository)" = true ]; then
  echo "::error::the core version is a commit count and needs the full history: use checkout with fetch-depth: 0"; exit 1
fi
# The JS core, the APK's versionName and /health all carry the DESKTOP version line plus the build number (owner order 2026-12-12):
#   <WKAppBotBaseVersion from csharp/Directory.Build.props>.<commits since the commit that introduced that base version>.<CI run number>
# e.g. 7.13.26.574. The patch is counted the way the desktop core counts it (VERSIONING.md: git pickaxe on the base version, commits since).
root="$(git rev-parse --show-toplevel)"
props="$root/csharp/Directory.Build.props"
base="$(sed -n 's#.*<WKAppBotBaseVersion>\([0-9][0-9.]*\)</WKAppBotBaseVersion>.*#\1#p' "$props" | head -n 1)"
[ -n "$base" ] || { echo "::error::no WKAppBotBaseVersion in csharp/Directory.Build.props"; exit 1; }
bump="$(git -C "$root" log -1 --format=%H -S"<WKAppBotBaseVersion>$base</WKAppBotBaseVersion>" -- csharp/Directory.Build.props)"
[ -n "$bump" ] || { echo "::error::cannot find the commit that introduced WKAppBotBaseVersion $base"; exit 1; }
patch="$(git -C "$root" rev-list --count "$bump"..HEAD)"
run="${GITHUB_RUN_NUMBER:-0}"
ver="$base.$patch.$run"
n="$patch"
python3 - "$dir/manifest.json" "$ver" <<'PY'
import json, sys
path, ver = sys.argv[1], sys.argv[2]
m = json.load(open(path))
m["version"] = ver
json.dump(m, open(path, "w"), separators=(",", ":"))
PY
# The loader refuses a core whose own core.version() differs from its verified manifest version, so core.js carries the same stamp.
sed -i "s/^var CORE_VERSION = \"[^\"]*\";/var CORE_VERSION = \"$ver\";/" "$dir/core.js"
grep -qxF "var CORE_VERSION = \"$ver\";" "$dir/core.js" || { echo "::error::could not stamp CORE_VERSION in $dir/core.js"; exit 1; }
echo "core version stamped: $ver (base $base, $patch commits since its bump $bump, run $run)"
if [ -n "${GITHUB_ENV:-}" ]; then echo "CORE_VERSION=$ver" >> "$GITHUB_ENV"; fi
