"""Synthetic-only test against the C proof built with libgit2; no user data."""
import ctypes
import pathlib
import os
import subprocess
import sys
import tempfile

lib = ctypes.CDLL(sys.argv[1])
save = lib.wk_dictation_archive
save.argtypes = (ctypes.c_char_p, ctypes.c_char_p, ctypes.c_size_t, ctypes.c_char_p,
                 ctypes.c_size_t, ctypes.POINTER(ctypes.c_char))
save.restype = ctypes.c_int

def commit(path, transcript, review):
    oid = ctypes.create_string_buffer(41)
    rc = save(os.fsencode(path), transcript, len(transcript), review, len(review), oid)
    return rc, oid.value.decode()

def git(path, *args):
    return subprocess.check_output(["git", f"--git-dir={path}", *args], stderr=subprocess.DEVNULL)

with tempfile.TemporaryDirectory() as tmp:
    repo = pathlib.Path(tmp) / "dictation.git"
    one = '{"original":"앱 봇","corrected":"AppBot"}\n'.encode()
    two = '{"original":"앱 봇","corrected":"AppBot","revision":2}\n'.encode()
    review = '{"original":"앱 봇","corrected":"AppBot","distinctSessions":2}\n'.encode()
    a, first = commit(repo, one, review)
    assert a == 0 and len(first) == 40
    assert git(repo, "show", first + ":transcript.jsonl") == one
    assert git(repo, "show", first + ":review-candidates.jsonl") == review
    assert git(repo, "remote") == b""
    assert commit(repo, one, review) == (1, first)
    b, second = commit(repo, two, b"")
    assert b == 0 and second != first
    assert git(repo, "rev-parse", second + "^").decode().strip() == first
    assert git(repo, "show", first + ":transcript.jsonl") == one
    assert git(repo, "show", second + ":transcript.jsonl") == two
    assert git(repo, "show", second + ":review-candidates.jsonl") == b""
    assert not os.stat(repo).st_mode & 0o077
    assert commit(repo, b"x\0y", b"")[0] == 2
    assert commit(repo, b"x" * (16 * 1024 * 1024 + 1), b"")[0] == 2
    git(repo, "remote", "add", "origin", "https://example.invalid/not-contacted")
    assert commit(repo, two, b"")[0] == 2
    existing = pathlib.Path(tmp) / "existing"
    existing.mkdir(mode=0o700)
    subprocess.check_call(["git", "init", "--bare", str(existing)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    assert commit(existing, one, review)[0] == 2
    sym = pathlib.Path(tmp) / "symlink"
    sym.symlink_to(existing, target_is_directory=True)
    assert commit(sym, one, review)[0] == 2
print("PASS native bare archive: content, distinct commits, dedup, history, private mode, fixed blobs, remote/unmarked/symlink/size/NUL refusal")
