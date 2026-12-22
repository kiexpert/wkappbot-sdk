#!/usr/bin/env bash
# Fail closed on the actual terminal instrumentation status, not just human-readable
# stream text. Android am instrument without -r pretty-prints the stream bundle
# and can omit INSTRUMENTATION_CODE altogether. See AOSP Instrument.TextStatusReporter.
archive_proof_result_ok() {
  awk '
  { sub(/\r$/, "", $0) }
  $0 == "PASS: local archive owner confirmation, cancel, real Android JNI Git object reopen, duplicate, history, review-only, privacy" { passes++ }
  /FAIL: local archive proof:|^INSTRUMENTATION_FAILED:|^onError:|^INSTRUMENTATION_RESULT: shortMsg=/ { failed=1 }
  /^INSTRUMENTATION_CODE:/ {
    codes++
    if ($0 != "INSTRUMENTATION_CODE: -1") failed=1
  }
  NF { last=$0 }
  END { exit !(passes==1 && codes==1 && !failed && last=="INSTRUMENTATION_CODE: -1") }
  ' "$1"
}
