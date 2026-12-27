#!/usr/bin/env bash
# Clone the private core repo at CORE_REF into ./core. Never prints the token.
# Env: GH_TOKEN (read access), CORE_REPO (owner/name), CORE_REF (branch, tag or sha; default main),
# CORE_CLONE:
#   full     (default) full history and all blobs, so the core's version rule (patch = commit count since
#            the version bump) works inside msbuild. A blob:none clone printed 7.12.0 on Windows (lazy blob
#            fetch fails inside the msbuild git call) while Linux/macOS printed 7.12.25.
#   tree     one commit, without history/ (most of the tree, no build reads it). For build jobs that are
#            GIVEN the patch number: every dotnet publish of such a job MUST pass WKAppBotPatch.
#   history  all commits and trees, no files but the version props: what core-patch.sh reads.
set -euo pipefail
# The script self-test workflows run every changed script with no inputs: syntax only there, nothing is cloned.
# Keyed on the workflow name, so a build that lost its CORE_REPO secret still fails below.
case "${GITHUB_WORKFLOW:-}" in
  'Script Self-Test'*) if [ -z "${CORE_REPO:-}" ]; then bash -n "$0"; echo "self-test OK: syntax only (nothing cloned)"; exit 0; fi ;;
esac
: "${GH_TOKEN:?WKAPPBOT_CORE_PAT secret is not set}"
: "${CORE_REPO:?CORE_REPO not set}"
ref="${CORE_REF:-main}"
url="https://x-access-token:${GH_TOKEN}@github.com/${CORE_REPO}.git"
mode="${CORE_CLONE:-full}"
start=$SECONDS
case "$mode" in full|tree|history) ;; *) echo "::error::unknown CORE_CLONE '$mode'"; exit 1 ;; esac
# RETRY: a dropped connection killed the full clone after about 5 minutes (run 52081608260). The network
# step is tried at most 3 times, waiting CORE_CLONE_WAIT_1 s (default 5) then CORE_CLONE_WAIT_2 s (default 15).
# Before each new try the half-written ./core is removed, but only when this script created it. After the
# last try the script exits with that try's own exit code.
clone_once() {
  case "$mode" in
    full)
      git clone --quiet --no-checkout "$url" core &&
      git -C core -c advice.detachedHead=false checkout --quiet "$ref" ;;
    tree)
      git init --quiet core &&
      git -C core remote add origin "$url" &&
      git -C core sparse-checkout set --no-cone '/*' '!/history/' &&
      git -C core fetch --quiet --depth 1 --filter=blob:none origin "$ref" &&
      git -C core -c advice.detachedHead=false checkout --quiet FETCH_HEAD ;;
    history)
      git clone --quiet --no-checkout --filter=blob:none "$url" core &&
      git -C core sparse-checkout set --no-cone /csharp/Directory.Build.props &&
      git -C core -c advice.detachedHead=false checkout --quiet "$ref" ;;
  esac
}
core_was_there=0
[ -e core ] && core_was_there=1
waits=("${CORE_CLONE_WAIT_1:-5}" "${CORE_CLONE_WAIT_2:-15}")
tries=0
while :; do
  tries=$((tries + 1))
  clone_once && break
  rc=$?
  if [ "$tries" -ge 3 ]; then exit "$rc"; fi
  echo "core clone try $tries failed (exit $rc): trying again" >&2
  if [ "$core_was_there" = 0 ]; then rm -rf core; fi
  sleep "${waits[$((tries - 1))]}"
done
sha=$(git -C core rev-parse HEAD)
echo "core: ${CORE_REPO}@${ref} -> ${sha} (mode: $mode, commits: $(git -C core rev-list --count HEAD), shallow: $(git -C core rev-parse --is-shallow-repository), $((SECONDS - start)) s)"
[ -n "${GITHUB_OUTPUT:-}" ] && echo "sha=${sha}" >> "$GITHUB_OUTPUT"
exit 0
