#!/usr/bin/env bash
set -euo pipefail
usage() {
  printf '%s\n' 'Usage: JARS=<pinned Kotlin/JDBC classpath> bash run-host.sh [--run]' \
    'See README for dependencies. No arguments and no JARS: help only (no test run).'
}
case $# in
  0) if [[ -z "${JARS:-}" ]]; then usage; exit 0; fi ;;
  1) case "$1" in --help|-h) usage; exit 0;; --run) ;; *) usage >&2; exit 2;; esac ;;
  *) usage >&2; exit 2 ;;
esac
: "${JARS:?Set JARS to the pinned Kotlin/JDBC compiler and runtime classpath in README.md}"
root=$(git rev-parse --show-toplevel)
here=$(cd "$(dirname "$0")" && pwd)
prod=android-appbot/app/src/main/java/kr/kivilab/appbot/ui
base=1d32c3f489e40f7644124f1facaa9a9d7c99a04c
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/base" "$work/candidate"
for f in Rank15LocalCandidateWriter.kt Rank15LocalCandidateSchema.kt; do
  git -C "$root" show "$base:$prod/$f" > "$work/base/$f"
  cp "$root/$prod/$f" "$work/candidate/$f"
done
for variant in base candidate; do
  java -cp "$JARS" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath "$JARS" "$work/$variant/Rank15LocalCandidateWriter.kt" "$work/$variant/Rank15LocalCandidateSchema.kt" "$here"/host/*.kt -d "$work/$variant/probe.jar"
done
java -cp "$work/base/probe.jar:$JARS" kr.kivilab.appbot.ui.ProbeKt baseline
java -cp "$work/candidate/probe.jar:$JARS" kr.kivilab.appbot.ui.ProbeKt patched
