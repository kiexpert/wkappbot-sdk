"""Actual native Git stream fixture. Synthetic private files only, no network."""
import ctypes, hashlib, os, pathlib, subprocess, sys, tempfile
lib=ctypes.CDLL(sys.argv[1]); f=lib.wk_dictation_archive_files
f.argtypes=[ctypes.c_char_p,ctypes.c_char_p,ctypes.c_char_p,ctypes.c_char_p]; f.restype=ctypes.c_int
with tempfile.TemporaryDirectory() as d:
    root=pathlib.Path(d);repo=root/"history.git";a=root/"text.jsonl";b=root/"review.jsonl"
    def private(p,body): p.write_bytes(body);p.chmod(0o600)
    def save(x=a,y=b):
        oid=ctypes.create_string_buffer(41);code=f(os.fsencode(repo),os.fsencode(x),os.fsencode(y),oid)
        return code,oid.value.decode()
    def git(*args):return subprocess.check_output(["git","--git-dir="+str(repo),*args],text=True).strip()
    private(a,b'{"synthetic":"first"}\n');private(b,b'')
    rc,first=save();assert rc==0 and len(first)==40
    assert save()==(1,first)
    line=b'{"synthetic":"' + b'x'*3900+b'"}\n'
    with a.open("wb") as out:
        for i in range(6000):out.write(line)
    size=a.stat().st_size;assert size > 16*1024*1024
    b.chmod(0o600)
    rc,second=save();assert rc==0 and second!=first
    assert git("rev-parse",second+"^")==first
    assert int(git("cat-file","-s",second+":transcript.jsonl"))==size
    h=hashlib.sha1(("blob "+str(size)+"\0").encode())
    with a.open("rb") as inp:
        for chunk in iter(lambda:inp.read(65536),b""):h.update(chunk)
    assert git("rev-parse",second+":transcript.jsonl")==h.hexdigest()
    assert save()==(1,second)
    # Failure after prior good ref must never replace it. Reject non-private and NUL.
    link=root/"symlink";link.symlink_to(a)
    assert save(link)[0]==2
    b.chmod(0o644);assert save()[0]==2;b.chmod(0o600)
    with a.open("ab") as out:out.write(b'\0')
    assert save()[0]==2
    assert git("rev-parse","refs/heads/local")==second
    assert git("show",first+":transcript.jsonl")=='{"synthetic":"first"}'
    print("PASS streamed local Git archive: >16 MiB exact blob, unchanged dedup, old objects, private/symlink/NUL and unchanged ref",size)
