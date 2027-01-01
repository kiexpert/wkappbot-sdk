#!/usr/bin/env bash
# Resolves the WkHush capture tracker JNI for CI and stages it through build-wkhush.sh.
#
# Usage: ci-wkhush.sh NDK STAGING ABI [STATE_FILE]
#        ci-wkhush.sh                      (self-test; needs no NDK and no network)
#
# Resolution order (first available wins):
#   1. WKHUSH_PREBUILT_DIR / WKHUSH_SRC_DIR already set by the caller
#   2. prebuilt artifact from the private core release: WK_WKHUSH_PREBUILT_RELEASE names a release of
#      CORE_REPO (default kiexpert/WKAppBot) with asset wkhush-prebuilt.tar.gz; needs WKAPPBOT_CORE_PAT.
#      WK_WKHUSH_PREBUILT_SHA256 is required and must match the tarball digest. A named release that cannot be used is an
#      error: the job never goes on to another source.
#   3. sparse checkout of the private core's wkhush/shorthand-cpp at WK_WKHUSH_CORE_REF (default WKSH_COMMIT,
#      else main); needs WKAPPBOT_CORE_PAT.
#   4. WKHUSH_ALLOW_STUB=1: skip (no digest, no shim); the job builds without the WkHush tracker. Not for a caller that
#      names WK_WKHUSH_PREBUILT_RELEASE or WK_WKHUSH_CORE_REF: there a missing key or a source that cannot be had is an error.
#
# State: WK_WKHUSH_SHA (64-hex digest, or empty when skipped) and WK_WKHUSH_SHIM (path to run_wasi_shim.js,
# or empty) are appended to $GITHUB_ENV, written as sha= / shim= to $GITHUB_OUTPUT, and written as shell
# assignments to STATE_FILE when one is given (for use in the same step).
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
build="$root/android-appbot/scripts/dictation-native/build-wkhush.sh"
shim_fallback="$root/android-appbot/scripts/dictation-native/wasm/run_wasi_shim.js"
core_repo="${CORE_REPO:-kiexpert/WKAppBot}"

note() { echo "ci-wkhush: $*" >&2; }

emit() {  # SHA SHIM STATE_FILE
  local sha="$1" shim="$2" state="${3:-}"
  if [[ -n "${GITHUB_ENV:-}" ]]; then
    { echo "WK_WKHUSH_SHA=$sha"; echo "WK_WKHUSH_SHIM=$shim"; } >> "$GITHUB_ENV"
  fi
  if [[ -n "${GITHUB_OUTPUT:-}" ]]; then
    { echo "sha=$sha"; echo "shim=$shim"; } >> "$GITHUB_OUTPUT"
  fi
  if [[ -n "$state" ]]; then
    printf "WK_WKHUSH_SHA='%s'\nWK_WKHUSH_SHIM='%s'\n" "$sha" "$shim" > "$state"
  fi
}

if [[ $# == 0 ]]; then
  # script-selftest.yml runs every changed .sh with no arguments on Windows: check syntax and the argument guard.
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  bash -n "$0"
  rc=0
  bash "$0" "$tmp" "$tmp/out" >/dev/null 2>&1 || rc=$?
  [[ $rc == 2 ]] || { echo "FAIL: a call without an ABI returned $rc, expected 2"; exit 1; }
  rc=0
  bash "$0" "$tmp" "$tmp/out" mips >/dev/null 2>&1 || rc=$?
  [[ $rc == 2 ]] || { echo "FAIL: a wrong ABI returned $rc, expected 2"; exit 1; }
  [[ ! -e "$tmp/out" ]] || { echo 'FAIL: a refused call created the staging folder'; exit 1; }
  # A private checkout played by a fake git, built by a fake cmake: the token reaches git as a header only and the build
  # not at all, and the shim that is handed on is the public one although the private tree has its own.
  mkdir -p "$tmp/repo/android-appbot/scripts" "$tmp/bin"
  cp -R "$root/android-appbot/scripts/dictation-native" "$tmp/repo/android-appbot/scripts/"
  cat > "$tmp/bin/git" <<'FAKE'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$FAKE_LOG/git-args"
printf '%s\n' "${GIT_CONFIG_VALUE_0:-}" >> "$FAKE_LOG/git-header"
[[ "$1" == -C ]] && dir="$2"
case " $* " in
  *" init "*) mkdir -p "${@: -1}" ;;
  *" rev-parse "*) echo 0123abcd ;;
  *" checkout "*)
    mkdir -p "$dir/wkhush/shorthand-cpp/wasm"
    : > "$dir/wkhush/shorthand-cpp/CMakeLists.txt"
    echo private-shim > "$dir/wkhush/shorthand-cpp/wasm/run_wasi_shim.js" ;;
esac
FAKE
  cat > "$tmp/bin/cmake" <<'FAKE'
#!/usr/bin/env bash
env >> "$FAKE_LOG/build-env"
if [[ "$1" == --build ]]; then echo library > "$2/libwk_shorthand_jni.so"; fi
FAKE
  cat > "$tmp/bin/gh" <<'FAKE'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$FAKE_LOG/gh-args"
case " $* " in *" good-release "*) ;; *) exit 1 ;; esac
while [[ $# -gt 1 && "$1" != --dir ]]; do shift; done
cp "$FAKE_TARBALL" "$2/wkhush-prebuilt.tar.gz"
FAKE
  chmod +x "$tmp/bin/git" "$tmp/bin/cmake" "$tmp/bin/gh"
  rc=0
  FAKE_LOG="$tmp" PATH="$tmp/bin:$PATH" GITHUB_ENV= GITHUB_OUTPUT= WKHUSH_PREBUILT_DIR= WKHUSH_SRC_DIR= WKHUSH_WASM_SHIM= \
    WK_WKHUSH_PREBUILT_RELEASE= WKHUSH_ALLOW_STUB= WKAPPBOT_CORE_PAT=selftest-token \
    bash "$tmp/repo/android-appbot/scripts/dictation-native/ci-wkhush.sh" "$tmp" "$tmp/built" arm64-v8a "$tmp/state" > "$tmp/log" 2>&1 || rc=$?
  [[ $rc == 0 && -f "$tmp/built/arm64-v8a/libwk_shorthand_jni.so" ]] || { echo "FAIL: a build from the private checkout returned $rc"; cat "$tmp/log"; exit 1; }
  want="Authorization: Basic $(printf 'x-access-token:selftest-token' | base64 | tr -d '\r\n')"
  grep -qxF "$want" "$tmp/git-header" || { echo 'FAIL: git did not get the token as a request header'; exit 1; }
  if grep -q selftest-token "$tmp/git-args" "$tmp/log"; then echo 'FAIL: the token is in a git argument or in the log'; exit 1; fi
  [[ -s "$tmp/build-env" ]] || { echo 'FAIL: the fake build did not run'; exit 1; }
  if grep -qF -e selftest-token -e "${want##* }" "$tmp/build-env"; then echo 'FAIL: the build received the core token'; exit 1; fi
  shim="$(. "$tmp/state"; printf '%s' "$WK_WKHUSH_SHIM")"
  cmp -s "$shim" "$shim_fallback" || { echo 'FAIL: the shim that is handed on is not the public one'; exit 1; }
  # The stub is allowed in all of these. A named core commit is built from the core. Nothing named and no key: nothing is
  # built, and git is never called. A named commit without a key, or one that cannot be fetched, is an error.
  pick() {  # NAME CORE_REF TOKEN -> rc; the logs of this one run are in $tmp/NAME
    mkdir -p "$tmp/$1"
    rc=0
    FAKE_LOG="$tmp/$1" PATH="$tmp/bin:$PATH" GITHUB_ENV= GITHUB_OUTPUT= WKHUSH_PREBUILT_DIR= WKHUSH_SRC_DIR= WKHUSH_WASM_SHIM= \
      WK_WKHUSH_PREBUILT_RELEASE= WKHUSH_ALLOW_STUB=1 WKSH_COMMIT= WK_WKHUSH_CORE_REF="$2" WKAPPBOT_CORE_PAT="$3" \
      bash "$tmp/repo/android-appbot/scripts/dictation-native/ci-wkhush.sh" "$tmp" "$tmp/$1/out" arm64-v8a > "$tmp/$1/log" 2>&1 || rc=$?
  }
  pick named pinned-commit selftest-token
  [[ $rc == 0 ]] && grep -q pinned-commit "$tmp/named/git-args" && grep -q '^WKHUSH_SRC_DIR=.*core-src' "$tmp/named/build-env" &&
    grep -q 'source: private core commit 0123abcd' "$tmp/named/log" ||
    { echo "FAIL: a named core commit did not build the core source (rc $rc)"; cat "$tmp/named/log"; exit 1; }
  pick unnamed "" ""
  [[ $rc == 0 && ! -e "$tmp/unnamed/build-env" && ! -e "$tmp/unnamed/git-args" && ! -e "$tmp/unnamed/out" ]] &&
    grep -q 'building without the WkHush capture tracker' "$tmp/unnamed/log" ||
    { echo "FAIL: with no commit named and no key the stub was not taken (rc $rc)"; cat "$tmp/unnamed/log"; exit 1; }
  pick nokey pinned-commit ""
  [[ $rc == 1 && ! -e "$tmp/nokey/build-env" ]] || { echo "FAIL: a named core commit without a key returned $rc or built another source"; exit 1; }
  # A named prebuilt release: its library is staged as it is. One that cannot be had, has another digest or lacks the ABI is
  # an error, and the core source is not fetched in its place although the key is there.
  mkdir -p "$tmp/pack/arm64-v8a"
  echo prebuilt-library > "$tmp/pack/arm64-v8a/libwk_shorthand_jni.so"
  (cd "$tmp/pack" && sha256sum arm64-v8a/libwk_shorthand_jni.so > SHA256SUMS && tar -czf "$tmp/pack.tgz" arm64-v8a SHA256SUMS)
  digest="$(sha256sum < "$tmp/pack.tgz" | cut -d' ' -f1)"
  prebuilt() {  # NAME RELEASE DIGEST ABI -> rc
    mkdir -p "$tmp/$1"
    rc=0
    FAKE_LOG="$tmp/$1" FAKE_TARBALL="$tmp/pack.tgz" PATH="$tmp/bin:$PATH" GITHUB_ENV= GITHUB_OUTPUT= WKHUSH_PREBUILT_DIR= WKHUSH_SRC_DIR= \
      WKHUSH_WASM_SHIM= WKHUSH_ALLOW_STUB=1 WKSH_COMMIT= WK_WKHUSH_CORE_REF= WKAPPBOT_CORE_PAT=selftest-token WKHUSH_PREBUILT_SHA256= \
      WKHUSH_PREBUILT_SHA256_ARM64_V8A= WKHUSH_PREBUILT_SHA256_X86_64= WK_WKHUSH_PREBUILT_RELEASE="$2" WK_WKHUSH_PREBUILT_SHA256="$3" \
      bash "$tmp/repo/android-appbot/scripts/dictation-native/ci-wkhush.sh" "$tmp" "$tmp/$1/out" "$4" > "$tmp/$1/log" 2>&1 || rc=$?
  }
  prebuilt packed good-release "$digest" arm64-v8a
  [[ $rc == 0 && ! -e "$tmp/packed/build-env" && ! -e "$tmp/packed/git-args" ]] &&
    cmp -s "$tmp/pack/arm64-v8a/libwk_shorthand_jni.so" "$tmp/packed/out/arm64-v8a/libwk_shorthand_jni.so" ||
    { echo "FAIL: a good prebuilt release was not staged (rc $rc)"; cat "$tmp/packed/log"; exit 1; }
  for bad in "norelease lost-release $digest arm64-v8a" "baddigest good-release $(printf '0%.0s' {1..64}) arm64-v8a" "noabi good-release $digest x86_64"; do
    read -r name release sum abi <<< "$bad"
    prebuilt "$name" "$release" "$sum" "$abi"
    [[ $rc == 1 && ! -e "$tmp/$name/out" && ! -e "$tmp/$name/build-env" && ! -e "$tmp/$name/git-args" ]] && grep -q 'no other source stands in' "$tmp/$name/log" ||
      { echo "FAIL: prebuilt case $name returned $rc or took another source"; cat "$tmp/$name/log"; exit 1; }
  done
  sed -i.bak 's/^\[\[ "\$1" == -C \]\]/case " $* " in *" fetch "*) exit 1;; esac\n&/' "$tmp/bin/git"
  pick gone missing-commit selftest-token
  [[ $rc == 1 && ! -e "$tmp/gone/build-env" ]] || { echo "FAIL: a core commit that cannot be fetched returned $rc or built another source"; exit 1; }
  echo 'PASS: syntax ok, a call without an ABI or with a wrong ABI exits 2, no staging folder created; private checkout: token only in the git header, none in the build, public shim handed on; a named prebuilt release or core commit is used or fails, the stub is only for a caller that names none'
  exit 0
fi
[[ $# == 3 || $# == 4 ]] || { echo 'Usage: ci-wkhush.sh NDK STAGING ABI [STATE_FILE]' >&2; exit 2; }
state="${4:-}"
case "$3" in arm64-v8a|x86_64) ;; *) exit 2;; esac

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# 2) prebuilt artifact from a private core release. Any failure is final for the job.
try_prebuilt_release() {  # ABI
  [[ -n "${WKAPPBOT_CORE_PAT:-}" ]] || return 1
  local abi="$1" dl="$tmp/prebuilt-dl" tgz got
  mkdir -p "$dl"
  if ! GH_TOKEN="$WKAPPBOT_CORE_PAT" gh release download "$WK_WKHUSH_PREBUILT_RELEASE" --repo "$core_repo" \
      --pattern wkhush-prebuilt.tar.gz --dir "$dl" --clobber >/dev/null 2>&1; then
    note "prebuilt release $WK_WKHUSH_PREBUILT_RELEASE of $core_repo has no downloadable wkhush-prebuilt.tar.gz"
    return 1
  fi
  tgz="$dl/wkhush-prebuilt.tar.gz"
  # The tarball digest (repository variable) is the trust anchor; the SHA256SUMS inside it only checks the copy.
  if [[ ! "${WK_WKHUSH_PREBUILT_SHA256:-}" =~ ^[a-fA-F0-9]{64}$ ]]; then
    echo "::error::WK_WKHUSH_PREBUILT_RELEASE is set but WK_WKHUSH_PREBUILT_SHA256 is missing or not a 64-hex SHA-256; refusing the unverified prebuilt tarball" >&2
    return 1
  fi
  got="$(sha256sum "$tgz" | cut -d' ' -f1)"
  if [[ "$got" != "${WK_WKHUSH_PREBUILT_SHA256,,}" ]]; then
    echo "::error::wkhush-prebuilt.tar.gz sha256 $got does not match WK_WKHUSH_PREBUILT_SHA256" >&2
    return 1
  fi
  mkdir -p "$tmp/prebuilt"
  tar -xzf "$tgz" -C "$tmp/prebuilt" || return 1
  [[ -f "$tmp/prebuilt/$abi/libwk_shorthand_jni.so" ]] || {
    note "wkhush-prebuilt.tar.gz has no $abi/libwk_shorthand_jni.so"
    return 1
  }
  note "source: prebuilt release $WK_WKHUSH_PREBUILT_RELEASE, archive sha256 $got"
  export WKHUSH_PREBUILT_DIR="$tmp/prebuilt"
  return 0
}

# 3) private core sparse checkout of wkhush/shorthand-cpp. Never prints the token.
try_core_source() {
  [[ -n "${WKAPPBOT_CORE_PAT:-}" ]] || return 1
  local dir="$tmp/core-src" ref="${WK_WKHUSH_CORE_REF:-${WKSH_COMMIT:-main}}"
  local url="https://github.com/${core_repo}.git" auth
  # The token travels in the environment as a request header: never in an argument, a URL or .git/config.
  auth="$(printf "x-access-token:%s" "$WKAPPBOT_CORE_PAT" | base64 | tr -d "\r\n")"
  local -x GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=http.https://github.com/.extraheader GIT_CONFIG_VALUE_0="Authorization: Basic $auth" GIT_TERMINAL_PROMPT=0
  git init -q "$dir" || return 1
  git -C "$dir" remote add origin "$url" >/dev/null 2>&1 || return 1
  git -C "$dir" sparse-checkout set --no-cone '/wkhush/shorthand-cpp/' >/dev/null 2>&1 || return 1
  if ! git -C "$dir" fetch -q --depth 1 --filter=blob:none origin "$ref" >/dev/null 2>&1; then
    note "private core $core_repo@$ref could not be fetched for wkhush/shorthand-cpp"
    return 1
  fi
  if ! git -C "$dir" -c advice.detachedHead=false checkout -q FETCH_HEAD >/dev/null 2>&1; then
    return 1
  fi
  git -C "$dir" remote remove origin >/dev/null 2>&1 || true
  [[ -f "$dir/wkhush/shorthand-cpp/CMakeLists.txt" ]] || {
    note "private core $core_repo@$ref has no wkhush/shorthand-cpp/CMakeLists.txt"
    return 1
  }
  note "source: private core commit $(git -C "$dir" rev-parse HEAD)"
  export WKHUSH_SRC_DIR="$dir/wkhush/shorthand-cpp"
  return 0
}

if [[ -n "${WKHUSH_PREBUILT_DIR:-}" || -n "${WKHUSH_SRC_DIR:-}" ]]; then
  note "source: given by the caller"
elif [[ -n "${WK_WKHUSH_PREBUILT_RELEASE:-}" ]]; then
  try_prebuilt_release "$3" || {
    echo "::error::WkHush unavailable: the named prebuilt release could not be used (it needs WKAPPBOT_CORE_PAT, the asset wkhush-prebuilt.tar.gz with this ABI, and its digest); no other source stands in for it" >&2
    exit 1
  }
elif ! try_core_source; then
  if [[ -z "${WK_WKHUSH_CORE_REF:-}" && "${WKHUSH_ALLOW_STUB:-}" == "1" ]]; then
    echo "::notice::WkHush: no prebuilt artifact or private core source; building without the WkHush capture tracker (WKHUSH_ALLOW_STUB=1)"
    emit "" "" "$state"
    exit 0
  fi
  echo "::error::WkHush unavailable: set WK_WKHUSH_PREBUILT_RELEASE (private release with wkhush-prebuilt.tar.gz), or WK_WKHUSH_CORE_REF + WKAPPBOT_CORE_PAT to build from private core wkhush/shorthand-cpp, or WKHUSH_ALLOW_STUB=1 to build without the tracker" >&2
  exit 1
fi

# Which run_wasi_shim.js this run ships. The APK carries this file as readable text, so it always comes from this public
# tree (or a path the caller names): a download from the private core supplies the compiled library and nothing else.
shim=""
if [[ -n "${WKHUSH_WASM_SHIM:-}" && -f "$WKHUSH_WASM_SHIM" ]]; then
  shim="$WKHUSH_WASM_SHIM"
elif [[ -f "$shim_fallback" ]]; then
  shim="$shim_fallback"
fi

# The download is over: the build and every program it starts run without the core token.
unset WKAPPBOT_CORE_PAT
sha="$(bash "$build" "$1" "$2" "$3")"
[[ "$sha" =~ ^[a-f0-9]{64}$ ]] || { echo "::error::build-wkhush.sh returned no 64-hex digest: '$sha'" >&2; exit 1; }
emit "$sha" "$shim" "$state"
note "WkHush $3 staged: sha256 $sha${shim:+ (wasm shim: $shim)}"
