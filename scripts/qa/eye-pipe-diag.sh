#!/usr/bin/env bash
# Eye pipe QA diagnostics (called by eye-pipe-timing.sh when the probe sees no [PIPE] line).
# Usage: eye-pipe-diag.sh <wkappbot binary> <verb args...>
# Prints the binary version line, the size and sha256 prefix of the launcher, and the tail of the probe stderr, so a missing
# route line is explained by evidence (which build ran, what it wrote) and not guessed.
BIN="$1"; shift
echo "DIAG binary: $BIN size=$(wc -c < "$BIN" 2>/dev/null) sha256=$( (sha256sum "$BIN" 2>/dev/null || shasum -a 256 "$BIN" 2>/dev/null) | cut -c1-16)"
echo "DIAG version: $("$BIN" --version 2>&1 | head -2 | tr '\n' ' ')"
python3 - "$BIN" "$@" <<'PY'
import os, subprocess, sys
p = subprocess.run([sys.argv[1]] + sys.argv[2:], env=dict(os.environ, WKAPPBOT_PIPE_TRACE="1"), capture_output=True, text=True, timeout=120)
err = p.stderr or ""
print("DIAG probe rc=%d stderr=%d chars stdout=%d chars" % (p.returncode, len(err), len(p.stdout or "")))
print("DIAG stderr tail: %s" % err[-600:].replace("\n", " | "))
PY
