"""Unpack one .tar.gz/.tgz/.zip for public-safety-scan.sh: python3 -I public-safety-unpack.py ARCHIVE EMPTY_DIR.

Only file contents are written, under EMPTY_DIR. A link is written as its target text, so that text is scanned too.
Exit 1 when the archive cannot be read in full or a member would land outside EMPTY_DIR.
"""
import os
import sys
import tarfile
import zipfile


def put(root, name, data):
    parts = [p for p in name.replace("\\", "/").split("/") if p not in ("", ".")]
    if not parts or ".." in parts:
        raise ValueError("unsafe member name")
    path = os.path.join(root, *parts)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "ab") as out:  # a repeated member name is appended: every copy is scanned
        out.write(data + b"\n")


def main(archive, root):
    if archive.lower().endswith(".zip"):
        with zipfile.ZipFile(archive) as z:
            for info in z.infolist():
                if not info.is_dir():
                    put(root, info.filename, z.read(info))
    else:
        with tarfile.open(archive, "r:gz") as t:
            for m in t:
                if m.isfile():
                    put(root, m.name, t.extractfile(m).read())
                elif m.issym() or m.islnk():
                    put(root, m.name, m.linkname.encode("utf-8", "surrogateescape"))
                elif not m.isdir():
                    raise ValueError("unexpected member type")


if __name__ == "__main__":
    try:
        main(sys.argv[1], sys.argv[2])
    except Exception as e:  # any unreadable archive is a refusal; the message may quote content, so only the type is shown
        print("unpack failed: " + type(e).__name__, file=sys.stderr)
        sys.exit(1)
