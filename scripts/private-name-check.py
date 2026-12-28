#!/usr/bin/env python3
"""Fail when a tracked text file of a git repository names one private repository.

Only the first 16 hex digits of sha256("OWNER/NAME") are known, so every
candidate token is hashed and compared. The name itself is never printed.

Usage: private-name-check.py ROOT --owner OWNER --hash HASH16 [--hash HASH16 ...]
Exit:  1 when any hit, 0 when none, 2 on a usage error or when ls-files fails.
"""
import argparse
import hashlib
import os
import re
import shutil
import subprocess
import sys

TOKEN = re.compile(r"[A-Za-z0-9._-]+")
HEX16 = re.compile(r"[0-9a-f]{16}")


def short_hash(owner, cand):
    return hashlib.sha256((owner + "/" + cand).encode("utf-8")).hexdigest()[:16]


def candidates(tok):
    """The token itself, plus the token without trailing dots and without .git."""
    stripped = tok.rstrip(".")
    if stripped.endswith(".git"):
        stripped = stripped[:-4]
    out = [tok]
    if stripped and stripped != tok:
        out.append(stripped)
    return out


def make_matcher(owner, hashes):
    cache = {}  # token -> bool, so each distinct token is hashed once

    def hit(tok):
        known = cache.get(tok)
        if known is None:
            known = False
            for cand in candidates(tok):
                for spelling in {cand, cand.lower()}:
                    if short_hash(owner, spelling) in hashes:
                        known = True
                        break
                if known:
                    break
            cache[tok] = known
        return known

    return hit


def scan_text(text, hit):
    """Return the 1-based line numbers that contain a matching token."""
    lines = []
    for number, line in enumerate(text.split("\n"), 1):
        for tok in TOKEN.findall(line):
            if hit(tok):
                lines.append(number)
                break
    return lines


def main(argv=None):
    ap = argparse.ArgumentParser(description="Check tracked files for one private repository name.")
    ap.add_argument("root")
    ap.add_argument("--owner", required=True)
    ap.add_argument("--hash", dest="hashes", action="append", required=True)
    args = ap.parse_args(argv)

    if not args.owner or "/" in args.owner:
        ap.error("--owner must be a bare owner name")
    hashes = set()
    for raw in args.hashes:
        value = raw.strip().lower()
        if not HEX16.fullmatch(value):
            ap.error("--hash must be 16 lower-case hex digits")
        hashes.add(value)

    try:
        proc = subprocess.run(
            ["git", "-C", args.root, "ls-files", "-z"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=False,
        )
    except OSError:
        print("ls-files could not run", file=sys.stderr)
        return 2
    if proc.returncode != 0:
        print("git ls-files failed", file=sys.stderr)
        return 2
    names = [n for n in proc.stdout.split(b"\0") if n]
    if not names:
        print("no tracked files", file=sys.stderr)
        return 2

    hit = make_matcher(args.owner, hashes)
    root_bytes = os.fsencode(args.root)
    files = 0
    total = 0
    for name in names:
        try:
            with open(os.path.join(root_bytes, name), "rb") as handle:
                data = handle.read()
        except OSError:
            continue  # deleted in the worktree, or a submodule directory
        if b"\0" in data[:8192]:
            continue  # binary
        files += 1
        text = data.decode("utf-8", errors="replace")
        path = os.fsdecode(name)
        for number in scan_text(text, hit):
            print(path + ":" + str(number))
            total += 1

    print("RESULT files=%d hits=%d" % (files, total))
    return 1 if total else 0


if __name__ == "__main__":
    # The script self-test job runs every changed script with no argument: there that means "test yourself".
    if len(sys.argv) == 1 and os.environ.get("GITHUB_ACTIONS") == "true":
        here = os.path.dirname(os.path.abspath(__file__))
        # which() follows PATH; a bare "bash" on Windows would start the WSL stub in System32.
        sys.exit(subprocess.run([shutil.which("bash") or "bash", os.path.join(here, "private-name-check-selftest.sh")], check=False).returncode)
    sys.exit(main())
