#!/usr/bin/env bash
# The upgrade proof's APKs before the emulator starts: each has its own versionCode, v1 and v2 one signer, the control another.
# `run` needs ANDROID_HOME and RUNNER_TEMP; with no argument it checks itself with stand-in build-tools.
set -eu

# apksigner is pinned to build-tools 34 ("Signer #1 certificate ..."); the wording of 37 ("V2 Signer: certificate ...") is read too.
signer() {
  "$BT/apksigner" verify --print-certs "$RUNNER_TEMP/$1.apk" \
    | sed -nE 's/^(Signer #1|V[0-9.]+ Signer:) certificate SHA-256 digest: ([0-9a-f]{64})$/\2/p' | sort -u
}
code() { "$BT/aapt2" dump badging "$RUNNER_TEMP/$1.apk" | sed -n "s/^package:.* versionCode='\([0-9]*\)'.*/\1/p"; }

check() {
  local pair got stable v2 control
  BT="$ANDROID_HOME/build-tools/34.0.0" # pinned, as the signing steps of the other jobs are
  for pair in upgrade-v1:1 upgrade-v2:2 upgrade-control:3 upgrade-debug-v1:1 upgrade-debug-v2:2; do
    got="$(code "${pair%:*}")"
    [ "$got" = "${pair#*:}" ] || { echo "FAIL: ${pair%:*} has versionCode '$got', wanted ${pair#*:}"; return 1; }
  done
  stable="$(signer upgrade-v1)"; v2="$(signer upgrade-v2)"; control="$(signer upgrade-control)"
  [ -n "$stable" ] && [ -n "$v2" ] && [ -n "$control" ] \
    || { echo "FAIL: no signer digest could be read from apksigner ($BT); its wording may have changed"; return 1; }
  [ "$v2" = "$stable" ] || { echo "FAIL: v1 and v2 do not share one signer"; return 1; }
  [ "$control" != "$stable" ] || { echo "FAIL: the control APK is not signed by another key"; return 1; }
  echo "PASS: versionCodes 1, 2, 3 and the signers are as built"
}

self_test() {
  local d a b
  d="$(mktemp -d)"; a="$(printf 'a%.0s' $(seq 64))"; b="$(printf 'b%.0s' $(seq 64))"
  mkdir -p "$d/sdk/build-tools/34.0.0"
  # a stand-in APK is one line: versionCode, wording, digest
  cat > "$d/sdk/build-tools/34.0.0/aapt2" <<'STUB'
#!/bin/sh
read -r code wording digest < "$3"; echo "package: name='x' versionCode='$code' versionName='1'"
STUB
  cat > "$d/sdk/build-tools/34.0.0/apksigner" <<'STUB'
#!/bin/sh
read -r code wording digest < "$3"
case "$wording" in old) p="Signer #1" ;; new) p="V2 Signer:" ;; *) exit 0 ;; esac
echo "$p certificate DN: CN=x"; echo "$p certificate SHA-256 digest: $digest"
STUB
  chmod +x "$d"/sdk/build-tools/34.0.0/*
  row() { # row <what> <text expected> <v1 wording digest> <v2 wording digest> <control wording digest>
    local out
    echo "1 $3" > "$d/upgrade-v1.apk"; echo "2 $4" > "$d/upgrade-v2.apk"; echo "3 $5" > "$d/upgrade-control.apk"
    echo "1 $3" > "$d/upgrade-debug-v1.apk"; echo "2 $4" > "$d/upgrade-debug-v2.apk"
    out="$(ANDROID_HOME="$d/sdk" RUNNER_TEMP="$d" check || true)"
    case "$out" in "$2"*) echo "PASS: $1" ;; *) echo "FAIL: $1: $out"; exit 1 ;; esac
  }
  row "build-tools 34 wording" "PASS" "old $a" "old $a" "old $b"
  row "build-tools 37 wording" "PASS" "new $a" "new $a" "new $b"
  row "two keys for v1 and v2" "FAIL: v1 and v2 do not share" "new $a" "new $b" "new $b"
  row "control signed by the same key" "FAIL: the control APK" "new $a" "new $a" "new $a"
  row "nothing readable" "FAIL: no signer digest" "none $a" "none $a" "none $b"
}

if [ "${1:-}" = run ]; then check; else self_test; fi
