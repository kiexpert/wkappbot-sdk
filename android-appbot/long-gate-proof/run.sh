#!/bin/sh
# run.sh GATE_DIR (prepare-harness.py's output): the long-command gate rows on the host, on quickjs-jvm 0.9.2.
set -eu
[ $# -ge 1 ] || { echo "PASS: long gate rows need a gate folder; android-appbot-build runs them"; exit 0; }
here="$(cd "$(dirname "$0")" && pwd)"
gate="$(cd "$1" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
# the pinned jar: a given file, the actions cache, Gradle's cache, Maven Central, then Google's mirror of Maven Central
path=app/cash/quickjs/quickjs-jvm/0.9.2/quickjs-jvm-0.9.2.jar
cache="${QUICKJS_CACHE:-$HOME/.cache/wk-quickjs}"
gradle="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches" -name quickjs-jvm-0.9.2.jar 2>/dev/null | head -1)"
sh "$here/fetch-pinned.sh" "$work/quickjs-jvm.jar" 69dd85591cd54bc1c725d21814767e759fc9c438f972857f5224cc5d26d106ec \
  "${QUICKJS_JAR:-}" "$cache/quickjs-jvm-0.9.2.jar" "$gradle" \
  "${QUICKJS_FIRST:-https://repo1.maven.org/maven2/$path}" "https://maven-central.storage-download.googleapis.com/maven2/$path"
mkdir -p "$cache" && cp "$work/quickjs-jvm.jar" "$cache/quickjs-jvm-0.9.2.jar"
javac -d "$work/classes" -cp "$work/quickjs-jvm.jar" \
  "$here/../app/src/main/java/kr/kivilab/appbot/LongCommandGate.java" "$here/LongGateProof.java"
java -cp "$work/classes:$work/quickjs-jvm.jar" LongGateProof "$gate/wkharness-long.js"
