#!/usr/bin/env python3
"""Run same native Git operations against an authenticated local HTTPS-only disposable server."""
import ctypes as c
import json
import subprocess
import sys
import tempfile
from pathlib import Path

if len(sys.argv) != 5:
    raise SystemExit("usage: owner-host-qa.py NATIVE_SO FIXTURE_SCRIPT CERT KEY")
_, so, fixture, cert, key = sys.argv
bridge = c.CDLL(so)
call = bridge.wk_git_owner_call
call.argtypes = [c.c_char_p] * 6 + [c.c_int] + [c.c_char_p] * 4 + [c.c_size_t]
call.restype = c.c_int
bridge.wk_git_is_github_remote.argtypes = [c.c_char_p]
bridge.wk_git_is_github_remote.restype = c.c_int
assert bridge.wk_git_is_github_remote(b"https://github.com/example/test.git") == 1
for url in (
    "http://github.com/example/test.git", "https://github.com.evil.invalid/example/test.git",
    "https://github.com@example.invalid/example/test.git", "https://github.com/example/test.git?token=bad",
    "https://github.com/example/test.git/extra", "https://127.0.0.1/example/test.git",
):
    assert not bridge.wk_git_is_github_remote(url.encode()), url
with tempfile.TemporaryDirectory(prefix="wk-native-owner-test-") as work, subprocess.Popen(
    [sys.executable, fixture, "--cert", cert, "--key", key], stdout=subprocess.PIPE, text=True,
) as server:
    try:
        info = json.loads(server.stdout.readline())
        path = str(Path(work) / "first").encode()
        url = info["url"].encode()
        proof_token = b"WKAPPBOT_SYNTHETIC_ONLY"
        branch = b"feature/dot-proof.1"
        cert = cert.encode()
        def native(verb, file=None, value=None, replace=None, *, checkout=path, slug=branch, token=proof_token, trust=cert, remote=url):
            out = c.create_string_buffer(96)
            ret = call(checkout, remote, token, slug, trust, None, verb, file, value, replace, out, len(out))
            return ret, out.value
        def expect(expected, verb, *args, **kwargs):
            result, output = native(verb, *args, **kwargs)
            assert result == expected, (verb, expected, result)
            return output
        def git(*args, repo=info["fixture"]):
            return subprocess.check_output(["git", "-C", repo, *args], text=True).strip()
        expect(10, 0, checkout=str(Path(work) / "wrong").encode(), token=b"wrong_fixture_token")
        expect(11, 0, checkout=str(Path(work) / "untrusted").encode(), trust=None)
        expect(5, 0, checkout=str(Path(work) / "not-found").encode(), remote=url.replace(b"fixture.git", b"missing.git"))
        expect(1, 0, checkout=str(Path(work) / "slash").encode(), slug=b"../main")
        for malformed in (b"-option", b"a:b", b"feature/.lock", b"feature//gap", b"x..y", b"@"):
            expect(1, 0, checkout=str(Path(work) / "bad-ref").encode(), slug=malformed)
        expect(2, 4)
        expect(0, 0)
        assert git("symbolic-ref", "HEAD", repo=path) == "refs/heads/feature/dot-proof.1"
        expect(1, 1, b"../outside.txt", b"must not write")
        expect(1, 1, b".git/config", b"must not write")
        expect(1, 1, b"nested/.GiT/config", b"must not write")
        nested = b"android-appbot/src/Settings.kt"
        expect(0, 1, nested, b"// ordinary source\n" + b"x" * 12_000)
        source_file = Path(path.decode()) / nested.decode()
        source_file.chmod(0o700)
        expect(0, 2, nested, b"ordinary source", b"updated source")
        native_source = expect(0, 3, nested, b"Commit nested source").decode()
        assert git("ls-tree", "-r", "--name-only", native_source, repo=path).splitlines() == [
            "android-appbot/src/Settings.kt", "fixture.txt"]
        assert git("ls-tree", "-r", native_source, nested.decode(), repo=path).startswith("100755 ")
        worktree = Path(path.decode())
        (worktree / "symlinked").symlink_to(work)
        expect(6, 1, b"symlinked/nope.kt", b"must not follow directory symlink")
        assert not (Path(work) / "nope.kt").exists()
        (worktree / "link.kt").symlink_to(Path(work) / "outside.kt")
        expect(6, 1, b"link.kt", b"must not follow file symlink")
        assert not (Path(work) / "outside.kt").exists()
        expect(3, 4, slug=b"other")
        # Normal file-write, literal 1-match edit, one-file commit, native authenticated push.
        expect(0, 1, b"proof.txt", b"initial proof\n")
        expect(6, 2, b"proof.txt", b"missing", b"must not mutate")
        expect(0, 2, b"proof.txt", b"initial", b"updated")
        expect(0, 1, b"uncommitted.txt", b"must stay out of commit\n")
        message = b"Native AppBot commit\n\n" + b"Detailed context for the change. " * 15
        oid = expect(0, 3, b"proof.txt", message).decode()
        assert git("show", "-s", "--format=%B", oid, repo=path) == message.decode().strip()
        expect(7, 3, b"proof.txt", b"Duplicate")
        # Prepare an independently divergent update before publishing the selected branch.
        rival = str(Path(work) / "rival").encode()
        expect(0, 0, checkout=rival)
        expect(0, 1, b"rival.txt", b"divergent data", checkout=rival)
        expect(0, 3, b"rival.txt", b"Divergent commit", checkout=rival)
        expect(10, 4, token=b"wrong_fixture_token")
        expect(11, 4, trust=None)
        assert git("for-each-ref", "--format=%(refname)", "refs/heads") == "refs/heads/main"
        assert git("rev-parse", "HEAD", repo=path) == oid
        expect(0, 4)
        assert git("rev-parse", "refs/heads/feature/dot-proof.1") == oid
        assert git("show", f"{oid}:proof.txt") == "updated proof"
        assert "uncommitted.txt" not in git("ls-tree", "--name-only", oid)
        assert git("rev-parse", "refs/heads/main") == info["main"]
        assert git("for-each-ref", "--format=%(refname)", "refs/heads").splitlines() == [
            "refs/heads/feature/dot-proof.1", "refs/heads/main"]
        expect(8, 4, checkout=rival)
        existing = str(Path(work) / "existing").encode()
        expect(0, 0, checkout=existing)
        assert git("rev-parse", "HEAD", repo=existing) == oid
        assert (Path(existing.decode()) / "proof.txt").read_text() == "updated proof\n"
        expect(0, 0, checkout=existing)  # Returning to a saved checkout is idempotent.
        expect(4, 0, checkout=existing, slug=b"other")
        main = str(Path(work) / "main").encode()
        expect(0, 0, checkout=main, slug=b"main")
        assert git("symbolic-ref", "HEAD", repo=main) == "refs/heads/main"
        expect(0, 1, b"protected.txt", b"authorized local commit only", checkout=main, slug=b"main")
        expect(0, 3, b"protected.txt", b"Local test", checkout=main, slug=b"main")
        expect(8, 4, checkout=main, slug=b"main")
        assert git("rev-parse", "refs/heads/main") == info["main"]
        assert git("rev-parse", "refs/heads/feature/dot-proof.1") == oid
        print("PASS exact non-prefixed ref, nested branch, edit/commit/HTTPS push, existing branch tip and remote protection of main")
        print("PASS nested source edit/commit (>8 KiB), symlink and Git metadata rejection, wrong branch and non-fast-forward guard")
        print("PASS credential versus certificate failure, rejected push leaves remote and local commit unchanged")
        print("Exact synthetic remote commit", oid)
    finally:
        server.terminate()
