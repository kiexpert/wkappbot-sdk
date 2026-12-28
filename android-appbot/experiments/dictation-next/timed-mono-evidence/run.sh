#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
java -m jdk.compiler/com.sun.tools.javac.Main -d "$work" TimedMonoEvidence.java TimedMonoEvidenceProof.java
java -cp "$work" TimedMonoEvidenceProof
