"""Rehydrate already-receipted public speech; never learn expected hashes from new bytes."""
import argparse
import concurrent.futures
import errno
import hashlib
import json
import os
from pathlib import Path
import tempfile
from urllib.parse import urlsplit
from urllib.request import urlopen

PINS = {
    "korean-tech-train-20261230": (
        "638fb1364ada8ec0c6f0c6ea890be4fd5a17c27d",
        "165cd8ac4c8d07f3c17513032cb9ea6871512057",
        "49630e3f081160a5226bdc0b533d48092faf35b7"),
    "korean-tech-train-v2-20261230": (
        "367ad7799016096635ce4250660703ce4266edd1",
        "c205bbda4606098e6007e69443f483d6fdc3f6fc",
        "6068c7d56968d0fe6e2576a4de46ac28ce525252"),
}


def check(ok, reason):
    if not ok:
        raise ValueError(reason)


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def git_blob(raw):
    return hashlib.sha1(b"blob "+str(len(raw)).encode()+b"\0"+raw).hexdigest()


def pinned(path, pin):
    raw = path.read_bytes()
    check(git_blob(raw) == pin, "committed receipt pin mismatch: "+path.name)
    return json.loads(raw), raw


def by_id(rows):
    check(isinstance(rows, list), "expected row list")
    result = {}
    for row in rows:
        i = row["row_idx"]
        check(type(i) is int and i >= 0 and i not in result, "invalid/duplicate row id")
        result[i] = row
    return result


def preflight(design, selection, receipt, private):
    public = by_id(selection)
    expected = by_id(receipt)
    local = by_id(private)
    check(public.keys() == expected.keys() == local.keys(), "receipt/selection row mismatch")
    result = []
    for i in public:
        x, b, pin = local[i], public[i], expected[i]
        r = x["row"]
        check(digest(r["id"].encode()) == b["source_id_sha"], "source identity mismatch")
        check(digest(("zeroth-source-group:"+str(r["speaker_id"])).encode()) == b["source_group_sha"],
              "source group mismatch")
        check(digest(r["text"].encode()) == b["transcript_sha"], "transcript digest mismatch")
        check(x["terms"] == b["eligible_terms"], "terms mismatch")
        check(len(r["audio"]) == 1, "audio source cardinality")
        url = r["audio"][0]["src"]
        u = urlsplit(url)
        check(u.scheme == "https" and u.netloc == "datasets-server.huggingface.co" and
              f"/--/{design['revision']}/--/default/train/{i}/" in u.path,
              "source URL mismatch")
        size, sha = pin["bytes"], pin["source_sha"]
        check(type(size) is int and 4 <= size <= 64*1024*1024 and
              isinstance(sha,str) and len(sha)==64 and all(x in "0123456789abcdef" for x in sha),
              "invalid expected audio receipt")
        result.append((i,url,size,sha))
    return result


def verify(raw, size, sha):
    check(len(raw) == size and raw[:4] == b"fLaC" and digest(raw) == sha,
          "audio bytes do not match the existing receipt")
    return raw


def fetch(url, size):
    with urlopen(url, timeout=45) as response:
        check(urlsplit(response.geturl()).scheme == "https", "unsafe redirect")
        return response.read(size+1)


def ensure_audio(cache, row, download=fetch):
    i,url,size,sha = row
    path = cache/f"audio-{i}.flac"
    check(not path.is_symlink(), "cache symlink refused")
    if path.exists():
        with path.open("rb") as f:
            verify(f.read(size+1),size,sha)
        return "cached"
    raw = verify(download(url,size),size,sha)
    # Only publish bytes after the existing digest validates. A concurrent
    # writer is checked, never replaced. No previously retained file is removed.
    with tempfile.NamedTemporaryFile(dir=cache, delete=False) as f:
        tmp = Path(f.name)
        f.write(raw)
    try:
        try:
            os.link(tmp,path)
        except FileExistsError:
            check(not path.is_symlink(), "cache symlink refused")
            with path.open("rb") as f:
                verify(f.read(size+1),size,sha)
        except OSError as error:
            if error.errno in (errno.EPERM, errno.EXDEV, errno.EOPNOTSUPP, errno.ENOSYS):
                raise ValueError("cache requires atomic hard-link support on the host filesystem; no file was replaced") from error
            raise
    finally:
        tmp.unlink()
    return "verified"


def run(folder, cache, private):
    pin = PINS.get(folder.name)
    check(pin is not None, "no committed acquisition receipt for this dataset revision")
    design, raw = pinned(folder/"design.json",pin[0])
    pub,_ = pinned(folder/"selection-manifest.json",pin[1])
    receipt,_ = pinned(folder/"audio-acquisition.json",pin[2])
    check(pub["design_sha"] == digest(raw), "selection design hash mismatch")
    plan = preflight(design,pub["selection"],receipt,json.loads(private.read_text(encoding="utf-8")))
    cache.mkdir(parents=True,exist_ok=True)
    workers = 3 if folder.name == "korean-tech-train-20261230" else 4
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        states = list(pool.map(lambda p:ensure_audio(cache,p),plan))
    # The immutable acquisition receipt is read, never rewritten.
    files = ("design.json","selection-manifest.json","audio-acquisition.json")
    unchanged = all(git_blob((folder/name).read_bytes()) == value for name,value in zip(files,pin))
    check(unchanged,"committed receipt changed during replay")
    print(json.dumps({"rows":len(states),"cached":states.count("cached"),
                      "verified":states.count("verified"),"receipts_unchanged":unchanged}))


def main(folder):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--run",action="store_true")
    p.add_argument("--cache-dir",type=Path)
    p.add_argument("--private-selection",type=Path)
    a = p.parse_args()
    if not a.run:
        p.print_help()
        return
    if a.cache_dir is None or a.private_selection is None:
        p.error("--run requires explicit cache and private-selection paths")
    run(folder,a.cache_dir.resolve(),a.private_selection.resolve())


if __name__ == "__main__":
    argparse.ArgumentParser(description=__doc__).print_help()
