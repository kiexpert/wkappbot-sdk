#!/usr/bin/env bash
# Approval binding: the dispatch inputs must match an entry the owner committed to the approval file.
#   usage: android-private-sign-approve.sh APPROVAL_JSON RUN_ID APK_SHA256 AGE_RECIPIENT
# An entry carries run_id, apk_sha256 and recipient_sha256 (sha256 of the age public key string, its fingerprint).
set -euo pipefail
if [[ $# -eq 0 ]]; then echo "usage: $0 APPROVAL_JSON RUN_ID APK_SHA256 AGE_RECIPIENT"; exit 0; fi
[[ $# -eq 4 && -f "$1" ]] || { echo "usage: $0 APPROVAL_JSON RUN_ID APK_SHA256 AGE_RECIPIENT" >&2; exit 2; }
fp="$(printf '%s' "$4" | sha256sum | cut -d' ' -f1)"
python3 - "$1" "$2" "$3" "$fp" <<'PY'
import json, sys
path, run_id, apk, fp = sys.argv[1:5]
try:
    entries = json.load(open(path)).get("approvals", [])
except Exception as e:
    sys.exit("approval file unreadable: %s" % e)
for e in entries:
    if str(e.get("run_id")) == run_id and e.get("apk_sha256") == apk and e.get("recipient_sha256") == fp:
        print("approval found for run %s (recipient fingerprint %s)" % (run_id, fp[:16])); sys.exit(0)
sys.exit("NOT APPROVED: no entry in %s matches run %s, apk %s, recipient fingerprint %s" % (path, run_id, apk[:16], fp[:16]))
PY
