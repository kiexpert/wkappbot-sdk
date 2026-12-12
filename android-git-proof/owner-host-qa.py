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
        branch = b"proof"
        cert = cert.encode()
        def native(verb, file=None, value=None, replace=None, *, checkout=path, slug=branch, token=proof_token, trust=cert):
            out = c.create_string_buffer(96)
            ret = call(checkout, url, token, slug, trust, None, verb, file, value, replace, out, len(out))
            return ret, out.value
        def expect(expected, verb, *args, **kwargs):
            result, output = native(verb, *args, **kwargs)
            assert result == expected, (verb, expected, result)
            return output
        def git(*args, repo=info["fixture"]):
            return subprocess.check_output(["git", "-C", repo, *args], text=True).strip()
        expect(5, 0, checkout=str(Path(work) / "wrong").encode(), token=b"wrong_fixture_token")
        expect(5, 0, checkout=str(Path(work) / "untrusted").encode(), trust=None)
        expect(1, 0, checkout=str(Path(work) / "slash").encode(), slug=b"../main")
        expect(2, 4)
        expect(0, 0)
        assert git("symbolic-ref", "HEAD", repo=path) == "refs/heads/appbot-test/proof"
        expect(1, 1, b"../outside.txt", b"must not write")
        expect(1, 1, b"config", b"must not write")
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
        expect(0, 4)
        assert git("rev-parse", "refs/heads/appbot-test/proof") == oid
        assert git("show", f"{oid}:proof.txt") == "updated proof"
        assert "uncommitted.txt" not in git("ls-tree", "--name-only", oid)
        assert git("rev-parse", "refs/heads/main") == info["main"]
        assert git("for-each-ref", "--format=%(refname)", "refs/heads").splitlines() == [
            "refs/heads/appbot-test/proof", "refs/heads/main"]
        rival = str(Path(work) / "rival").encode()
        expect(0, 0, checkout=rival)
        expect(0, 1, b"rival.txt", b"divergent data", checkout=rival)
        expect(0, 3, b"rival.txt", b"Divergent commit", checkout=rival)
        expect(8, 4, checkout=rival)
        assert git("rev-parse", "refs/heads/appbot-test/proof") == oid
        print("PASS native clone/branch, literal edit, selected-file commit and authenticated fixture HTTPS push; main/protected scope unchanged")
        print("PASS missing repo, wrong credential/trust, path traversal, wrong branch, no-op, non-fast-forward guard")
        print("Exact synthetic remote commit", oid)
    finally:
        server.terminate()
