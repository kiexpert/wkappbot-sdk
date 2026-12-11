#!/usr/bin/env bash
# One source for the Android core version (it always showed 1.0.0 because the manifest was hard-coded and every build and every
# signed channel manifest read it): 1.0.N, N = the number of commits that touched the core's own files (core.js, manifest.json).
# N rises whenever the core changes and stays the same otherwise. Stamps assets/core/manifest.json in the working tree, so
# the APK build and the signed channel manifest of the same run agree. Needs the full history (checkout fetch-depth: 0).
# Usage: android-core-version.sh [ASSETS_CORE_DIR]   (default: android-appbot/app/src/main/assets/core)
set -eu
dir="${1:-android-appbot/app/src/main/assets/core}"
[ -f "$dir/manifest.json" ] && [ -f "$dir/core.js" ] || { echo "::error::no core manifest.json/core.js in $dir"; exit 1; }
if [ "$(git -C "$dir" rev-parse --is-shallow-repository)" = true ]; then
  echo "::error::the core version is a commit count and needs the full history: use checkout with fetch-depth: 0"; exit 1
fi
n="$(git -C "$dir" rev-list --count HEAD -- core.js manifest.json)"
ver="1.0.$n"
if [ "$n" -lt 1 ] || [ "$ver" = "1.0.0" ]; then echo "::error::the stamped core version would be $ver"; exit 1; fi
python3 - "$dir/manifest.json" "$ver" <<'PY'
import json, sys
path, ver = sys.argv[1], sys.argv[2]
m = json.load(open(path))
m["version"] = ver
json.dump(m, open(path, "w"), separators=(",", ":"))
PY
echo "core version stamped: $ver ($n commits touched the core files)"
if [ -n "${GITHUB_ENV:-}" ]; then echo "CORE_VERSION=$ver" >> "$GITHUB_ENV"; fi
