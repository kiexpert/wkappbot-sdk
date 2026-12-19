#!/usr/bin/env python3
"""Vendors the kih node judge (tools/wkjs minus selftests, corpora and recorded parity fixtures, plus the rule files REFLEX.md and CLAUDE.md)
byte-identical from ONE pinned kih sha into services/wksig/vendor/kih, and writes MANIFEST.json (sha256 per file).
  python3 android-appbot/scripts/vendor-kih.py --kih PATH_TO_KIH_CHECKOUT --sha FULL_KIH_SHA   copy and write the manifest
  python3 android-appbot/scripts/vendor-kih.py --check [--kih PATH]                             exit 1 when disk differs from the manifest;
                                                                                               with --kih also when a file differs from the git blob at the pinned sha
The copy comes from `git archive SHA`, so a file is exactly the blob at that sha (no checkout state, no line-ending conversion)."""
import hashlib, io, json, pathlib, subprocess, sys, tarfile

root = pathlib.Path(__file__).resolve().parents[2]
dest = root / "services/wksig/vendor/kih"
manifest_path = dest / "MANIFEST.json"
RULE_FILES = ["REFLEX.md", "CLAUDE.md", "global-REFLEX.md", "global-CLAUDE.md"]
PATHS = ["tools/wkjs"] + RULE_FILES


def wanted(name):
    n = name.replace("\\", "/")
    if "selftest" in n or "/corpus/" in n or n.endswith("-recorded.json") or n.endswith(".ps1") or n.endswith(".mjs"):
        return False
    return n.startswith("tools/wkjs/") or n in RULE_FILES


def arg(flag):
    return sys.argv[sys.argv.index(flag) + 1] if flag in sys.argv else None


def sha256(b):
    return hashlib.sha256(b).hexdigest()


def disk_files():
    out = {}
    for p in sorted(dest.rglob("*")):
        # .tmp holds runtime stamps of the guards (emergency-edit writes them under the harness root it lives in) and .bak holds editor backups: neither is vendored
        if p.is_file() and p.name != "MANIFEST.json" and not (set(p.relative_to(dest).parts) & {".tmp", ".bak"}):
            out[p.relative_to(dest).as_posix()] = sha256(p.read_bytes())
    return out


def vendor(kih, sha):
    data = subprocess.run(["git", "-C", kih, "archive", sha] + PATHS, check=True, capture_output=True).stdout
    full = subprocess.run(["git", "-C", kih, "rev-parse", sha], check=True, capture_output=True, text=True).stdout.strip()
    files = {}
    with tarfile.open(fileobj=io.BytesIO(data)) as tf:
        for m in tf.getmembers():
            if m.isfile() and wanted(m.name):
                files[m.name] = tf.extractfile(m).read()
    if dest.exists():
        for p in sorted(dest.rglob("*"), reverse=True):
            if p.is_file():
                p.unlink()
    for name, b in files.items():
        t = dest / name
        t.parent.mkdir(parents=True, exist_ok=True)
        t.write_bytes(b)
    manifest = {"kihSha": full, "files": {n: sha256(b) for n, b in sorted(files.items())}}
    manifest_path.write_text(json.dumps(manifest, indent=1, sort_keys=True) + "\n", encoding="utf-8")
    print("vendored %d files from kih %s" % (len(files), full))


def check(kih):
    m = json.loads(manifest_path.read_text(encoding="utf-8"))
    disk = disk_files()
    bad = []
    if disk != m["files"]:
        bad += ["disk differs from manifest: " + n for n in sorted(set(disk) ^ set(m["files"]))[:5]]
        bad += ["hash differs: " + n for n in sorted(disk) if n in m["files"] and disk[n] != m["files"][n]][:5]
    if kih and not bad:
        for n, h in m["files"].items():
            blob = subprocess.run(["git", "-C", kih, "show", m["kihSha"] + ":" + n], capture_output=True).stdout
            if sha256(blob) != h:
                bad.append("not the blob at the pinned sha: " + n)
                break
    for b in bad:
        print(b)
    print("vendor check: %s (%d files, kih %s)" % ("FAIL" if bad else "OK", len(m["files"]), m["kihSha"][:8]))
    return 1 if bad else 0


if "--check" in sys.argv:
    sys.exit(check(arg("--kih")))
if not (arg("--kih") and arg("--sha")):
    print(__doc__)  # no arguments (the Script Self-Test workflow runs a script bare): print the usage and succeed
    sys.exit(0)
vendor(arg("--kih"), arg("--sha"))
