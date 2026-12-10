#!/usr/bin/env bash
set -euo pipefail
test "${1:-}" = "" || exit 2
workspace=/data/local/tmp/wk_git_proof_run
adb shell "mkdir -p $workspace"
trap 'adb shell "rm -rf $workspace"' EXIT
adb push out-git/fixture "$workspace/fixture"
adb push out-git/x86_64/wk_git_proof "$workspace/wk_git_proof"
adb shell "chmod 755 $workspace/wk_git_proof"
# Reject silent writes, covering every fixture file, including Git metadata.
snapshot() {
  adb shell "cd $workspace && find fixture -type f -print | sort | xargs sha256sum" | tr -d '\r'
}
before="$(snapshot)"
[[ "$before" == *"fixture/.git/index"* ]]
result="$(adb shell "cd $workspace && env -u HOME ./wk_git_proof" | tr -d '\r')"
printf '%s\n' "$result"
expected=$'libgit2 version 1.9.7\nstatus: tracked modified; untracked detected\nlog: expected HEAD commit\ndiff: expected before/after'
[[ "$result" == "$expected" ]]
[[ "$(snapshot)" == "$before" ]]
echo 'Read-only proof: all fixture file hashes unchanged.'
