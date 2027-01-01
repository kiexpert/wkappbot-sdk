#!/usr/bin/env bash
# Stages libwk_shorthand_jni.so and prints only its SHA-256 digest on stdout.
#
# Usage: build-wkhush.sh NDK STAGING ABI     (ABI: arm64-v8a | x86_64)
#        build-wkhush.sh                     (self-test of the argument checks and JNI wiring; needs no NDK)
#
# Where the library comes from (first match wins):
#   1. WKHUSH_PREBUILT_DIR  prebuilt tree: <dir>/<ABI>/libwk_shorthand_jni.so. Copy + SHA-256 check only:
#                           no source, no CMake, no NDK. Expected digest comes from WKHUSH_PREBUILT_SHA256_<ABI>
#                           (arm64-v8a -> WKHUSH_PREBUILT_SHA256_ARM64_V8A), WKHUSH_PREBUILT_SHA256,
#                           <dir>/<ABI>/libwk_shorthand_jni.so.sha256, <dir>/<ABI>.sha256 or <dir>/SHA256SUMS.
#   2. WKHUSH_SRC_DIR       external (private) source tree whose CMakeLists.txt builds the wk_shorthand_jni target.
#   3. experiments/wk-shorthand-cpp   legacy in-repo source (present until the public cleanup merge).
#   4. none of the above with WKHUSH_ALLOW_STUB=1: safe no-op, nothing is staged, no digest is printed
#                           (stderr says STUB); exit 0. CI then builds the APK without the WkHush capture tracker.
#   5. none of the above: exit 1 with guidance.
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
legacy_src="$root/experiments/wk-shorthand-cpp"

err() { echo "build-wkhush: $*" >&2; }

abi_upper_var() {  # arm64-v8a -> ARM64_V8A
  local a="${1//-/_}"
  printf '%s' "${a^^}"
}

expected_prebuilt_sha() {  # DIR ABI -> prints the expected digest (may be empty)
  local dir="$1" abi="$2" v f
  v="WKHUSH_PREBUILT_SHA256_$(abi_upper_var "$abi")"
  if [[ -n "${!v:-}" ]]; then printf '%s' "${!v}"; return 0; fi
  if [[ -n "${WKHUSH_PREBUILT_SHA256:-}" ]]; then printf '%s' "$WKHUSH_PREBUILT_SHA256"; return 0; fi
  for f in "$dir/$abi/libwk_shorthand_jni.so.sha256" "$dir/$abi.sha256"; do
    if [[ -f "$f" ]]; then tr -d '\r' < "$f" | awk 'NF {print $1; exit}'; return 0; fi
  done
  if [[ -f "$dir/SHA256SUMS" ]]; then
    tr -d '\r' < "$dir/SHA256SUMS" | awk -v abi="$abi" 'NF >= 2 {
      f = $2; sub(/^\*/, "", f); sub(/^\.\//, "", f)
      if (f == abi "/libwk_shorthand_jni.so" || f == "libwk_shorthand_jni.so") { print $1; exit }
    }'
  fi
}

if [[ $# == 0 ]]; then
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  # The self-test never inherits the caller's source/prebuilt knobs: it tests the argument checks alone.
  rc=0
  WKHUSH_PREBUILT_DIR= WKHUSH_SRC_DIR= WKHUSH_ALLOW_STUB= bash "$0" "$tmp" "$tmp/out" mips >/dev/null 2>&1 || rc=$?
  [[ $rc == 2 ]] || { echo "FAIL: a wrong ABI returned $rc, expected 2"; exit 1; }
  rc=0
  WKHUSH_PREBUILT_DIR= WKHUSH_SRC_DIR= WKHUSH_ALLOW_STUB= bash "$0" "$tmp/no-ndk" "$tmp/out" arm64-v8a >/dev/null 2>&1 || rc=$?
  [[ $rc != 0 ]] || { echo 'FAIL: a missing NDK folder was accepted'; exit 1; }
  rc=0
  WKHUSH_PREBUILT_DIR= WKHUSH_SRC_DIR= WKHUSH_ALLOW_STUB= bash "$0" "$tmp" "$tmp/out" >/dev/null 2>&1 || rc=$?
  [[ $rc == 2 ]] || { echo "FAIL: a call without an ABI returned $rc, expected 2"; exit 1; }
  [[ ! -e "$tmp/out" ]] || { echo 'FAIL: a refused call created the staging folder'; exit 1; }
  # prebuilt path: no NDK needed, only libwk_shorthand_jni.so is staged, a digest mismatch is refused
  # without creating the staging folder.
  mkdir -p "$tmp/prebuilt/arm64-v8a"
  printf 'wk-hush-selftest-fixture' > "$tmp/prebuilt/arm64-v8a/libwk_shorthand_jni.so"
  want="$(sha256sum "$tmp/prebuilt/arm64-v8a/libwk_shorthand_jni.so" | cut -d' ' -f1)"
  got="$(WKHUSH_PREBUILT_DIR="$tmp/prebuilt" WKHUSH_PREBUILT_SHA256="$want" WKHUSH_PREBUILT_SHA256_ARM64_V8A= WKHUSH_PREBUILT_SHA256_X86_64= WKHUSH_SRC_DIR= bash "$0" "$tmp/no-ndk" "$tmp/pbout" arm64-v8a)"
  [[ "$got" == "$want" && "$(ls -A "$tmp/pbout/arm64-v8a")" == "libwk_shorthand_jni.so" ]] ||
    { echo 'FAIL: prebuilt staging did not copy exactly libwk_shorthand_jni.so with its digest'; exit 1; }
  rc=0
  WKHUSH_PREBUILT_DIR="$tmp/prebuilt" WKHUSH_PREBUILT_SHA256="$(printf '0%.0s' {1..64})" WKHUSH_PREBUILT_SHA256_ARM64_V8A= WKHUSH_PREBUILT_SHA256_X86_64= WKHUSH_SRC_DIR= bash "$0" "$tmp/no-ndk" "$tmp/badout" arm64-v8a >/dev/null 2>&1 || rc=$?
  [[ $rc == 1 && ! -e "$tmp/badout" ]] || { echo 'FAIL: a prebuilt digest mismatch was accepted or created the staging folder'; exit 1; }
  # A source that is named but wrong fails even with the stub allowed: it never falls through to another source.
  refused() {  # LABEL PREBUILT_DIR SRC_DIR
    rc=0
    WKHUSH_PREBUILT_DIR="$2" WKHUSH_SRC_DIR="$3" WKHUSH_ALLOW_STUB=1 WKHUSH_PREBUILT_SHA256="$want" WKHUSH_PREBUILT_SHA256_ARM64_V8A= WKHUSH_PREBUILT_SHA256_X86_64= \
      bash "$0" "$tmp" "$tmp/refused" arm64-v8a > "$tmp/refused.out" 2>/dev/null || rc=$?
    [[ $rc == 1 && ! -e "$tmp/refused" && ! -s "$tmp/refused.out" ]] || { echo "FAIL: $1 returned $rc, expected 1 with nothing staged"; exit 1; }
  }
  mkdir -p "$tmp/empty"
  refused "a WKHUSH_PREBUILT_DIR that does not exist" "$tmp/no-such-dir" ""
  refused "a WKHUSH_PREBUILT_DIR without the library" "$tmp/empty" ""
  refused "a WKHUSH_SRC_DIR without CMakeLists.txt" "" "$tmp/empty"
  # A private tree that does not compile: its exit code is reported, the source line the compiler quotes is not.
  mkdir -p "$tmp/fakebin" "$tmp/private"
  : > "$tmp/private/CMakeLists.txt"
  printf "%s\n" "#!/usr/bin/env bash" "echo private-source-line" "echo private-source-line >&2" "exit 7" > "$tmp/fakebin/cmake"
  chmod +x "$tmp/fakebin/cmake"
  rc=0
  PATH="$tmp/fakebin:$PATH" WKHUSH_PREBUILT_DIR= WKHUSH_SRC_DIR="$tmp/private" WKHUSH_ALLOW_STUB= \
    bash "$0" "$tmp" "$tmp/privout" arm64-v8a > "$tmp/private.log" 2>&1 || rc=$?
  [[ $rc == 7 ]] || { echo "FAIL: a failed private build returned $rc, expected 7"; exit 1; }
  grep -q "configure failed with exit code 7" "$tmp/private.log" || { echo "FAIL: a failed private build did not name its step"; exit 1; }
  if grep -q private-source-line "$tmp/private.log"; then echo "FAIL: a private build printed compiler output"; exit 1; fi
  # JNI wiring is checked in whichever source tree this checkout has; a prebuilt-only checkout has none.
  wiring=""
  if [[ -f "$legacy_src/CMakeLists.txt" ]]; then wiring="$legacy_src/CMakeLists.txt"; fi
  if [[ -n "${WKHUSH_SRC_DIR:-}" && -f "$WKHUSH_SRC_DIR/CMakeLists.txt" ]]; then wiring="$WKHUSH_SRC_DIR/CMakeLists.txt"; fi
  if [[ -n "$wiring" ]]; then
    grep -Eq 'add_library\(wk_shorthand_jni SHARED [^)]*wk_resonance_jni\.cpp' "$wiring" ||
      { echo 'FAIL: wk_shorthand_jni does not list wk_resonance_jni.cpp'; exit 1; }
    echo 'PASS: wrong ABI and missing ABI exit 2, missing NDK folder refused, no staging folder created; prebuilt digest check stages one file; wk_shorthand_jni lists wk_resonance_jni.cpp'
  else
    echo 'PASS: wrong ABI and missing ABI exit 2, missing NDK folder refused, no staging folder created; prebuilt digest check stages one file; no source tree in this checkout (wiring check skipped)'
  fi
  exit 0
fi
[[ $# == 3 ]] || { echo 'Usage: build-wkhush.sh NDK STAGING ABI' >&2; exit 2; }
case "$3" in arm64-v8a|x86_64) ;; *) exit 2;; esac

# 1) prebuilt artifact: copy + digest check only
if [[ -n "${WKHUSH_PREBUILT_DIR:-}" ]]; then
  dir="$WKHUSH_PREBUILT_DIR"
  so="$dir/$3/libwk_shorthand_jni.so"
  [[ -f "$so" ]] || { err "WKHUSH_PREBUILT_DIR=$dir has no $3/libwk_shorthand_jni.so"; exit 1; }
  want="$(expected_prebuilt_sha "$dir" "$3" | tr -d '[:space:]' | tr 'A-F' 'a-f')"
  [[ -n "$want" ]] || {
    err "WKHUSH_PREBUILT_DIR=$dir: no expected SHA-256 for $3 (set WKHUSH_PREBUILT_SHA256_$(abi_upper_var "$3")/WKHUSH_PREBUILT_SHA256 or ship $3.sha256 / SHA256SUMS)"
    exit 1
  }
  got="$(sha256sum "$so" | cut -d' ' -f1)"
  [[ "$got" == "$want" ]] || { err "prebuilt $3/libwk_shorthand_jni.so sha256 $got does not match expected $want"; exit 1; }
  mkdir -p "$2/$3"
  out="$(cd "$2/$3" && pwd)"
  cp "$so" "$out/.libwk_shorthand_jni.so.tmp"
  got="$(sha256sum "$out/.libwk_shorthand_jni.so.tmp" | cut -d' ' -f1)"
  [[ "$got" == "$want" ]] || { rm -f "$out/.libwk_shorthand_jni.so.tmp"; err "copied prebuilt sha256 $got does not match expected $want"; exit 1; }
  mv -f "$out/.libwk_shorthand_jni.so.tmp" "$out/libwk_shorthand_jni.so"
  printf '%s\n' "$got"
  exit 0
fi

# 2) external source / 3) legacy source
if [[ -n "${WKHUSH_SRC_DIR:-}" ]]; then
  src="$WKHUSH_SRC_DIR"
  [[ -f "$src/CMakeLists.txt" ]] || { err "WKHUSH_SRC_DIR=$src has no CMakeLists.txt"; exit 1; }
elif [[ -f "$legacy_src/CMakeLists.txt" ]]; then
  src="$legacy_src"
else
  # 4) explicit safe stub, 5) nothing at all
  if [[ "${WKHUSH_ALLOW_STUB:-}" == "1" ]]; then
    err "STUB: no WkHush source or prebuilt artifact is configured; nothing was staged (WKHUSH_ALLOW_STUB=1)"
    exit 0
  fi
  err "no WkHush source or prebuilt artifact: set WKHUSH_PREBUILT_DIR (prebuilt <ABI>/libwk_shorthand_jni.so with SHA-256), WKHUSH_SRC_DIR (private wkhush/shorthand-cpp checkout), or WKHUSH_ALLOW_STUB=1 to build without the WkHush tracker"
  exit 1
fi
[[ -d "$1" ]] || { err "NDK folder not found: $1"; exit 1; }
ndk="$(cd "$1" && pwd)"
mkdir -p "$2/$3"
out="$(cd "$2/$3" && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
# An external tree is private and this log is public: compiler output quotes source lines, so only the step name
# and its exit code are printed. The in-repo source is public already, so its output stays visible.
run_step() {  # NAME COMMAND...
  local name="$1" rc=0
  shift
  if [[ -n "${WKHUSH_SRC_DIR:-}" ]]; then
    "$@" > "$tmp/$name.log" 2>&1 || rc=$?
    [[ $rc == 0 ]] || err "$name failed with exit code $rc; its output is withheld because WKHUSH_SRC_DIR is private (build that tree locally to read it)"
  else
    "$@" >&2 || rc=$?
  fi
  return $rc
}
run_step configure cmake -S "$src" -B "$tmp" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$3" -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_static \
  -DCMAKE_BUILD_TYPE=Release
run_step compile cmake --build "$tmp" --target wk_shorthand_jni -j 4
cp "$tmp/libwk_shorthand_jni.so" "$out/"
sha256sum "$out/libwk_shorthand_jni.so" | cut -d' ' -f1
