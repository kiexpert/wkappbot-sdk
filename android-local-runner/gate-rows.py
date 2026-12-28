"""Rows for the phone's shell gate as prepare-harness.py extracts it: the whole command is judged.

usage: gate-rows.py GATE_DIR [SHELL ...]   (GATE_DIR is what prepare-harness.py wrote; shells default to sh)
       gate-rows.py                        (nothing to do without a folder)
"""
import json
import pathlib
import subprocess
import sys
import time


def verdict(shell, gate, command):
    """Exit code of the gate for one Bash command, and how long it took."""
    request = json.dumps({"session_id": "rows", "hook_event_name": "PreToolUse", "tool_name": "Bash", "cwd": "/tmp",
                          "tool_input": {"command": command}}).replace("\\/", "/")
    began = time.monotonic()
    done = subprocess.run([shell, str(gate), "pre"], input=request.encode(), capture_output=True, timeout=30,
                          env={"PATH": "/usr/bin:/bin", "HOME": "/tmp", "WKHARNESS_LITE_DIR": "/tmp"})
    return done.returncode, (time.monotonic() - began) * 1000


def main(folder, shells):
    gate = pathlib.Path(folder) / "wkharness-lite.sh"
    bad = "git push --force origin main"
    filler = "echo " + "a" * 2100 + "; "
    rows = [("a short harmless command is allowed", "ls -l", 0),
            ("a forbidden command is refused", bad, 2),
            ("a forbidden command after 2100 filler characters is refused", filler + bad, 2),
            ("a forbidden command inside $( ) is refused", f"echo $({bad})", 2),
            ("a forbidden command inside backquotes is refused", f"echo `{bad}`", 2),
            ("a forbidden command inside $( ) after 2100 filler characters is refused", filler + f"echo $({bad})", 2),
            ("a harmless command of 900 bytes is allowed", "echo " + "a" * 900, 0)]
    passed = total = 0
    for shell in shells:
        for label, command, want in rows:
            code, _ = verdict(shell, gate, command)
            total += 1
            passed += code == want
            print(f"{'PASS' if code == want else 'FAIL'} {shell}: {label} (exit {code})")
        for size in (100, 500, 1000, 1100, 2000):
            code, ms = verdict(shell, gate, "echo " + "a" * (size - 5))
            print(f"MEASURE {shell}: {size} bytes -> exit {code} in {ms:.0f} ms")
    print(f"RESULT {passed}/{total}")
    return 0 if passed == total else 1


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print("PASS: nothing to run without a gate folder")
        sys.exit(0)
    sys.exit(main(sys.argv[1], sys.argv[2:] or ["sh"]))
