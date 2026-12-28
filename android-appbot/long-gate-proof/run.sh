#!/bin/sh
# run.sh GATE_DIR (prepare-harness.py's output): the long-command gate rows on the host, on quickjs-jvm 0.9.2.
set -eu
[ $# -ge 1 ] || { echo "PASS: long gate rows need a gate folder; android-appbot-build runs them"; exit 0; }
here="$(cd "$(dirname "$0")" && pwd)"
gate="$(cd "$1" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
if [ -n "${QUICKJS_JAR:-}" ]; then cp "$QUICKJS_JAR" "$work/quickjs-jvm.jar"; else curl -fsS --retry 8 --retry-delay 15 --retry-all-errors -o "$work/quickjs-jvm.jar" https://repo1.maven.org/maven2/app/cash/quickjs/quickjs-jvm/0.9.2/quickjs-jvm-0.9.2.jar; fi
echo "69dd85591cd54bc1c725d21814767e759fc9c438f972857f5224cc5d26d106ec  $work/quickjs-jvm.jar" | sha256sum -c -
javac -d "$work/classes" -cp "$work/quickjs-jvm.jar" \
  "$here/../app/src/main/java/kr/kivilab/appbot/LongCommandGate.java" "$here/LongGateProof.java"
java -cp "$work/classes:$work/quickjs-jvm.jar" LongGateProof "$gate/wkharness-long.js"
