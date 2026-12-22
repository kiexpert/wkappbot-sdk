#!/usr/bin/env bash
# Host-only parser regression tests; no adb, phone, transcript or GitHub access.
set -euo pipefail
source "$(dirname "$0")/android-dictation-local-git-result.sh"
tmp="$(mktemp)"
trap 'rm -f "$tmp"' EXIT
marker='PASS: local archive owner confirmation, cancel, real Android JNI Git object reopen, duplicate, history, review-only, privacy'
ok() { printf '%s' "$1" > "$tmp"; archive_proof_result_ok "$tmp"; }
bad() { printf '%s' "$1" > "$tmp"; if archive_proof_result_ok "$tmp"; then echo "FAIL: malformed archive proof accepted" >&2; exit 1; fi; }
# Exact sanitized pretty stream from run 50985130608 job 157402446386:
# marker appeared but no raw terminal status. It must remain a failed proof.
bad "$(printf '\n%s\n\n' "$marker")"
# Documented raw output (-w -r) sends stream and terminal result separately.
ok "$(printf 'INSTRUMENTATION_RESULT: stream=\n%s\n\nINSTRUMENTATION_CODE: -1\n' "$marker")"
ok "$(printf 'INSTRUMENTATION_RESULT: stream=\r\n%s\r\n\r\nINSTRUMENTATION_CODE: -1\r\n' "$marker")"
bad "$(printf 'INSTRUMENTATION_RESULT: stream=\n%s\nINSTRUMENTATION_CODE: 0\n' "$marker")"
bad "$(printf 'INSTRUMENTATION_CODE: -1\n')"
bad "$(printf '%s\nINSTRUMENTATION_CODE: -10\n' "$marker")"
bad "$(printf '%s\nINSTRUMENTATION_CODE: 0\nINSTRUMENTATION_CODE: -1\n' "$marker")"
bad "$(printf '%s\nINSTRUMENTATION_CODE: -1\nINSTRUMENTATION_CODE: -1\n' "$marker")"
bad "$(printf '%s\nFAIL: local archive proof: fixture failure\nINSTRUMENTATION_CODE: -1\n' "$marker")"
bad "$(printf '%s\nINSTRUMENTATION_CODE: -1\nonError: fixture\n' "$marker")"
bad "$(printf '%s extra\nINSTRUMENTATION_CODE: -1\n' "$marker")"
bad "$(printf '%s\n%s\nINSTRUMENTATION_CODE: -1\n' "$marker" "$marker")"
# A producer/adb error must still fail even with otherwise valid raw output.
if ! (printf '%s\nINSTRUMENTATION_CODE: -1\n' "$marker"; exit 7) | tee "$tmp" >/dev/null ||
   ! archive_proof_result_ok "$tmp"; then
  : # expected: pipefail catches transport failure before parser
else
  echo "FAIL: failed instrument process accepted" >&2
  exit 1
fi
echo "PASS: archive proof result parser 13/13 (raw success, CRLF, pretty-only, missing, canceled, contradictory, duplicate, failure, partial markers)"
