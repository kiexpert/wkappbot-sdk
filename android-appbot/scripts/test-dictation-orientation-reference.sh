#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
java -m jdk.compiler/com.sun.tools.javac.Main -d "$work" app/src/main/java/kr/kivilab/appbot/ui/DictationOrientationReference.java scripts/dictation-orientation-proof/DictationOrientationReferenceProof.java
java -cp "$work" kr.kivilab.appbot.ui.DictationOrientationReferenceProof
