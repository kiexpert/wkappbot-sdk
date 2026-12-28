#!/usr/bin/env python3
"""Stress the native owner Git ops (the same C code the app ships, host build) against the synthetic local origin.

  usage: owner-host-stress.py NATIVE_SO FIXTURE_SCRIPT CERT KEY

  A. 200 commits with random file edits while a second client polls `git status` the whole time: no error, no status that names a path
     the run never wrote, a clean tree after every commit, and HEAD equal to the oid the native commit returned (system git is the judge).
  B. Kill the process mid-commit (SIGKILL, 8 rounds at random moments): the repository must stay consistent (`git fsck --strict` clean) and the
     next native write + commit must still succeed, i.e. no stale index.lock blocks it.
Prints RESULT n/n; exits non-zero on any failed check. Synthetic loopback origin and fake credential only.
"""
import ctypes as c
import json
import os
import random
import signal
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

TOKEN = b"WKAPPBOT_SYNTHETIC_ONLY"


def load(so):
    bridge = c.CDLL(so)
    call = bridge.wk_git_owner_call
    call.argtypes = [c.c_char_p] * 6 + [c.c_int] + [c.c_char_p] * 4 + [c.c_size_t]
    call.restype = c.c_int
    return call


def native(call, url, cert, checkout, slug, verb, file=None, value=None, replace=None):
    out = c.create_string_buffer(96)
    ret = call(checkout, url, TOKEN, slug, cert, None, verb, file, value, replace, out, len(out))
    return ret, out.value


def child(so, checkout, url, cert, slug):
    """Commit forever until the parent kills this process."""
    call = load(so)
    n = 0
    while True:
        n += 1
        name = f"k{n % 5}.txt".encode()
        r, _ = native(call, url.encode(), cert.encode(), checkout.encode(), slug.encode(), 1, name, f"killed {n} {time.time()}\n".encode() * 40)
        if r == 0:
            native(call, url.encode(), cert.encode(), checkout.encode(), slug.encode(), 3, name, f"child commit {n}".encode())


def main():
    if len(sys.argv) == 7 and sys.argv[1] == "--child":
        child(*sys.argv[2:7])
        return
    if len(sys.argv) != 5:
        raise SystemExit("usage: owner-host-stress.py NATIVE_SO FIXTURE_SCRIPT CERT KEY")
    _, so, fixture, cert, key = sys.argv
    call = load(so)
    results = []

    def check(name, ok, detail=""):
        results.append(bool(ok))
        print(("PASS " if ok else "FAIL ") + name + ((" -- " + str(detail)[:300]) if detail and not ok else ""))

    with tempfile.TemporaryDirectory(prefix="wk-native-stress-") as work, subprocess.Popen(
        [sys.executable, fixture, "--cert", cert, "--key", key], stdout=subprocess.PIPE, text=True,
    ) as server:
        try:
            info = json.loads(server.stdout.readline())
            url = info["url"].encode()
            certb = cert.encode()
            nat = lambda checkout, slug, verb, *a: native(call, url, certb, checkout, slug, verb, *a)
            git = lambda *a, repo: subprocess.run(["git", "--no-optional-locks", "-C", repo, *a], capture_output=True, text=True)

            # ---- A: 200 commits, random edits, concurrent status poller
            repo = str(Path(work) / "stress")
            slug = b"stress/run"
            r, _ = nat(repo.encode(), slug, 0)
            check("A0 branch-create/clone for the stress checkout", r == 0, r)
            names = [f"dir{i % 3}/file{i}.txt" for i in range(12)]
            allowed = set(names)
            stop = threading.Event()
            poll = {"runs": 0, "errors": [], "foreign": []}

            def poller():
                while not stop.is_set():
                    p = git("status", "--porcelain", repo=repo)
                    poll["runs"] += 1
                    if p.returncode != 0:
                        poll["errors"].append(p.stderr.strip()[:200])
                    for line in p.stdout.splitlines():
                        path = line[3:].strip().strip('"')
                        if path.endswith("/"):
                            continue  # a new directory is listed with its trailing slash while its first file is untracked
                        if path.rsplit("/", 1)[-1] == ".wk-appbot-edit-tmp":
                            continue  # the app's own in-flight atomic-write temp, visible for an instant between create and rename
                        if path not in allowed:
                            poll["foreign"].append(line)
                    time.sleep(0.01)

            t = threading.Thread(target=poller, daemon=True)
            t.start()
            rnd = random.Random(1218)
            bad_commit = []
            dirty_after = []
            for i in range(200):
                name = rnd.choice(names)
                body = (f"edit {i} " + "".join(rnd.choice("abcdefghij \n") for _ in range(rnd.randint(20, 3000)))).encode()
                rw, _ = nat(repo.encode(), slug, 1, name.encode(), body)
                rc, oid = nat(repo.encode(), slug, 3, name.encode(), f"stress commit {i}".encode())
                if rw != 0 or rc != 0:
                    bad_commit.append((i, rw, rc))
                    continue
                head = git("rev-parse", "HEAD", repo=repo).stdout.strip()
                if head != oid.decode():
                    bad_commit.append((i, "head!=oid", head, oid))
                st = git("status", "--porcelain", repo=repo).stdout.strip()
                if st:
                    dirty_after.append((i, st[:120]))
            stop.set()
            t.join(timeout=5)
            check("A1 200 write+commit rounds all succeeded, HEAD equals the returned oid each time", not bad_commit, bad_commit[:3])
            check("A2 the tree is clean after every commit", not dirty_after, dirty_after[:3])
            check(f"A3 concurrent status poller ({poll['runs']} runs): no error", not poll["errors"], poll["errors"][:3])
            check("A4 concurrent status poller: never named a path the run did not write", not poll["foreign"], poll["foreign"][:3])
            count = git("rev-list", "--count", "HEAD", repo=repo).stdout.strip()
            check("A5 history has the seed plus exactly the rounds that committed", count == str(1 + 200 - len(bad_commit)), count)
            fs = git("fsck", "--strict", repo=repo)
            check("A6 git fsck --strict is clean after the stress run", fs.returncode == 0, fs.stdout + fs.stderr)

            # ---- B: SIGKILL mid-commit, then the repository must still work
            krepo = str(Path(work) / "killed")
            kslug = "stress/killed"
            r, _ = nat(krepo.encode(), kslug.encode(), 0)
            check("B0 branch-create/clone for the kill checkout", r == 0, r)
            lock_seen = 0
            fsck_bad = []
            after_bad = []
            for rnd_i in range(8):
                p = subprocess.Popen([sys.executable, __file__, "--child", so, krepo, url.decode(), cert, kslug])
                time.sleep(random.Random(rnd_i).uniform(0.15, 0.6))
                os.kill(p.pid, signal.SIGKILL)
                p.wait()
                if (Path(krepo) / ".git" / "index.lock").exists():
                    lock_seen += 1
                fs = git("fsck", "--strict", repo=krepo)
                if fs.returncode != 0:
                    fsck_bad.append((rnd_i, (fs.stdout + fs.stderr)[:200]))
                # the restarted app: the next write + commit must go through (a stale index.lock would block it)
                rw, _ = nat(krepo.encode(), kslug.encode(), 1, b"after-kill.txt", f"after kill {rnd_i}\n".encode())
                rc, oid = nat(krepo.encode(), kslug.encode(), 3, b"after-kill.txt", f"after kill commit {rnd_i}".encode())
                if rw != 0 or rc != 0:
                    locks = sorted(str(q.relative_to(krepo)) for q in (Path(krepo) / ".git").rglob("*.lock"))
                    after_bad.append((rnd_i, rw, rc, (Path(krepo) / ".git" / "index.lock").exists(), locks))
            check("B1 git fsck --strict clean after every kill", not fsck_bad, fsck_bad[:2])
            check("B2 the next native write + commit succeeds after every kill (no stale lock file blocks it)", not after_bad,
                  f"{after_bad[:2]} (index.lock was present after {lock_seen} of 8 kills)")
            print(f"INFO index.lock present right after the kill in {lock_seen} of 8 rounds")

            # ---- C: a LIVE slow writer (lock held 3 s) must be waited for, never have its lock removed
            head_ref = git("symbolic-ref", "HEAD", repo=krepo).stdout.strip()
            lock_path = Path(krepo) / ".git" / (head_ref + ".lock")
            lock_path.parent.mkdir(parents=True, exist_ok=True)
            held = threading.Event()
            live = {"still_there_at_release": None}

            def slow_writer():
                lock_path.write_bytes(b"")
                held.set()
                time.sleep(3.0)
                live["still_there_at_release"] = lock_path.exists()
                try:
                    lock_path.unlink()
                except FileNotFoundError:
                    pass

            rw, _ = nat(krepo.encode(), kslug.encode(), 1, b"live.txt", b"live writer\n")
            tw = threading.Thread(target=slow_writer)
            tw.start()
            held.wait(5)
            t0 = time.time()
            rc, oid = nat(krepo.encode(), kslug.encode(), 3, b"live.txt", b"live writer commit")
            tw.join()
            check("C1 a live writer's ref lock (held 3 s) is waited for, not removed, and the commit then succeeds",
                  rw == 0 and rc == 0 and live["still_there_at_release"] is True and not lock_path.exists(),
                  f"write={rw} commit={rc} lock_present_when_writer_released={live['still_there_at_release']} waited={time.time() - t0:.1f}s")
        finally:
            server.terminate()
    print(f"RESULT {sum(results)}/{len(results)}")
    sys.exit(0 if all(results) and results else 1)


if __name__ == "__main__":
    main()
