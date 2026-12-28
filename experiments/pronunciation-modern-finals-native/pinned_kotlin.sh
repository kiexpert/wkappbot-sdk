#!/usr/bin/env bash
# Centralized immutable Kotlin dependency manifest. Worker shards re-verify from source.
set -euo pipefail

if [[ $# -eq 0 ]]; then
  echo 'Usage: pinned_kotlin.sh --fetch|--verify DIRECTORY (fetch only in preparation job)'
  exit 0
fi
[[ $# -eq 2 ]] || exit 2
mode=$1
dep=$2
[[ "$mode" == --fetch || "$mode" == --verify ]] || exit 2
pins=(
  'org/jetbrains/kotlin/kotlin-compiler-embeddable/2.0.20/kotlin-compiler-embeddable-2.0.20.jar a3604bf350c8bcce27102158bbb383fa4d1814bc486aaed59f278eada51ff6ad'
  'org/jetbrains/kotlin/kotlin-daemon-embeddable/2.0.20/kotlin-daemon-embeddable-2.0.20.jar 5bd5113b85ab8528e192e2bb3fc197f5bc3448bcdbd058790b37fd37f4ee57af'
  'org/jetbrains/kotlin/kotlin-reflect/1.6.10/kotlin-reflect-1.6.10.jar 3277ac102ae17aad10a55abec75ff5696c8d109790396434b496e75087854203'
  'org/jetbrains/kotlin/kotlin-script-runtime/2.0.20/kotlin-script-runtime-2.0.20.jar fe97002a6798f7207564648919d6eeccfb338b95dc04b48886d856655bc64a4e'
  'org/jetbrains/kotlin/kotlin-stdlib/2.0.20/kotlin-stdlib-2.0.20.jar fb169596659a518357c4b2c16f43dc75ab1c4980565ed4b4a317a050e5e39006'
  'org/jetbrains/annotations/13.0/annotations-13.0.jar ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478'
  'org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.6.4/kotlinx-coroutines-core-jvm-1.6.4.jar c24c8bb27bb320c4a93871501a7e5e0c61607638907b197aef675513d4c820be'
  'org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330.jar c5fd725bffab51846bf3c77db1383c60aaaebfe1b7fe2f00d23fe1b7df0a439d'
)

entry_count() { find "$dep" -mindepth 1 -maxdepth 1 -printf . | wc -c; }
verify() {
  [[ -d "$dep" && ! -L "$dep" ]] || { echo 'Missing dependency bundle' >&2; return 1; }
  [[ "$(entry_count)" -eq "${#pins[@]}" ]] || { echo 'Unexpected dependency bundle contents' >&2; return 1; }
  for pin in "${pins[@]}"; do
    read -r path hash <<< "$pin"
    dest="$dep/${path##*/}"
    [[ -f "$dest" && ! -L "$dest" ]] || { echo "Missing or unsafe dependency: ${path##*/}" >&2; return 1; }
    printf '%s  %s\n' "$hash" "$dest" | sha256sum -c -
  done
}
if [[ "$mode" == --fetch ]]; then
  mkdir -p "$dep"
  [[ ! -L "$dep" && "$(entry_count)" -eq 0 ]] || { echo 'Fetch requires an empty dependency directory' >&2; exit 1; }
  for pin in "${pins[@]}"; do
    read -r path hash <<< "$pin"
    dest="$dep/${path##*/}"
    # Only one preparation job performs downloads; transient retry respects
    # server Retry-After (curl default), with bounded attempts and total job timeout.
    curl --proto '=https' --tlsv1.2 --fail --silent --show-error --location \
      --retry 2 --retry-max-time 240 --max-time 180 \
      "https://repo.maven.apache.org/maven2/$path" --output "$dest"
    printf '%s  %s\n' "$hash" "$dest" | sha256sum -c -
  done
fi
verify
