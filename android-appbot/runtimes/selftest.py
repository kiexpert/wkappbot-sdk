"""Self-test of prepare.py's own work on small made-up inputs: no network, no NDK.

usage: selftest.py   (also what `prepare.py` without arguments runs)
"""
import hashlib
import io
import pathlib
import struct
import sys
import tarfile
import tempfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import prepare  # noqa: E402
import tools  # noqa: E402
import mirror as mirror_files  # noqa: E402


def check(condition, label):
    if not condition:
        raise SystemExit(f"FAIL: {label}")
    print(f"PASS: {label}")


def elf_with_dynamic(strings):
    """A minimal ELF64: one loaded segment holding a dynamic table and its string table."""
    table = b"\0" + b"".join(s.encode() + b"\0" for s in strings)
    dynamic_at, strings_at = 64 + 2 * 56, 64 + 2 * 56 + 3 * 16
    total = strings_at + len(table)
    header = b"\x7fELF\x02\x01\x01" + bytes(9) + struct.pack("<HHIQQQIHHHHHH", 3, 183, 1, 0, 64, 0, 0, 64, 56, 2, 64, 0, 0)
    load = struct.pack("<IIQQQQQQ", 1, 4, 0, 0, 0, total, total, 16384)
    dyn = struct.pack("<IIQQQQQQ", 2, 4, dynamic_at, dynamic_at, dynamic_at, 48, 48, 8)
    entries = struct.pack("<QQQQQQ", 5, strings_at, 10, len(table), 0, 0)
    return header + load + dyn + entries + table


def icu_library(names):
    """A minimal ELF64 whose one data section is an ICU common data package with these items."""
    info = struct.pack("<HHBBBB4s4s4s", 20, 0, 0, 0, 2, 0, b"CmnD", bytes([1, 0, 0, 0]), bytes(4))
    header = struct.pack("<HBB", 32, 0xDA, 0x27) + info + bytes(32 - 4 - len(info))
    at = 4 + 8 * len(names)
    name_at = []
    for name in names:
        name_at.append(at)
        at += len(name) + 1
    at = (at + 15) & ~15
    data_at = [at + 16 * i for i in range(len(names))]
    toc = bytearray(at + 16 * len(names))
    struct.pack_into("<I", toc, 0, len(names))
    for i, name in enumerate(names):
        struct.pack_into("<II", toc, 4 + 8 * i, name_at[i], data_at[i])
        toc[name_at[i]:name_at[i] + len(name)] = name.encode()
        toc[data_at[i]:data_at[i] + 16] = name.encode()[-16:].ljust(16, b".")
    package = header + bytes(toc)
    sections = 64 + len(package)
    elf = b"\x7fELF\x02\x01\x01" + bytes(9) + struct.pack("<HHIQQQIHHHHHH", 3, 183, 1, 0, 0, sections, 0, 64, 56, 0, 64, 1, 0)
    section = struct.pack("<IIQQQQIIQQ", 0, 1, 2, 64, 64, len(package), 0, 0, 16, 0)
    return elf + package + section


def release_tar(files):
    """A .tar.gz of {name: bytes}, the way a release archive is packed."""
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w:gz") as tar:
        for name, body in files.items():
            info = tarfile.TarInfo(name)
            info.size = len(body)
            tar.addfile(info, io.BytesIO(body))
    return buffer.getvalue()


def run():
    check(tools.plain("libncursesw.so.6") == "libncursesw.so" and tools.plain("libbz2.so.1.0") == "libbz2.so"
          and tools.plain("libevent_core-2.1.so") == "libevent_core-2.1.so", "a versioned library loses only its version")
    renamed, done = prepare.rename_dynamic(
        elf_with_dynamic(["libz.so.1", "libother.so", prepare.TERMUX_RUNPATH]), prepare.RENAMES)
    check(b"\0libwkz.so\0" in renamed and b"libz.so.1" not in renamed, "a needed name is rewritten in place")
    check(b"\0$ORIGIN\0" in renamed and b"com.termux" not in renamed, "the run path becomes the file's own folder")
    check(b"\0libother.so\0" in renamed and len(done) == 2, "other names are left alone")
    try:
        prepare.rename_dynamic(elf_with_dynamic(["a.so"]), {"a.so": "longer.so"})
        check(False, "a longer name is refused")
    except SystemExit as error:
        check("longer" in str(error), "a longer name is refused")

    names = ["icudt79l/de.res", "icudt79l/en.res", "icudt79l/ko_KR.res", "icudt79l/res_index.res", "icudt79l/root.res",
             "icudt79l/curr/fr.res", "icudt79l/curr/ko.res", "icudt79l/ibm-949.cnv"]
    trimmed = prepare.trim_icu(icu_library(names))
    toc = trimmed[32:]
    count, = struct.unpack_from("<I", toc, 0)
    kept = {}
    for i in range(count):
        name_at, data_at = struct.unpack_from("<II", toc, 4 + 8 * i)
        kept[toc[name_at:toc.index(0, name_at)].decode()] = toc[data_at:data_at + 16]
    check(sorted(kept) == sorted(n for n in names if not n.endswith(("de.res", "fr.res"))), "only other locales are dropped")
    check(all(body == name.encode()[-16:].ljust(16, b".") for name, body in kept.items()), "each kept item keeps its data")

    with tempfile.TemporaryDirectory() as folder:
        cache = pathlib.Path(folder)
        pin = {"name": "x", "version": "1", "url": "unused", "sha256": hashlib.sha256(b"good").hexdigest()}
        (cache / pin["sha256"]).write_bytes(b"good")
        check(prepare.fetch(pin, cache) == b"good", "the pinned bytes are accepted")
        (cache / pin["sha256"]).write_bytes(b"tampered")
        try:
            prepare.fetch(pin, cache)
            check(False, "other bytes are refused")
        except SystemExit as error:
            check("pin mismatch" in str(error), "other bytes are refused")
    with tempfile.TemporaryDirectory() as folder:
        root = pathlib.Path(folder)
        for name in ("mirror", "upstream", "cache"):
            (root / name).mkdir()
        digest = hashlib.sha256(b"good").hexdigest()
        pin = {"name": "x", "version": "1", "url": (root / "upstream" / "x.deb").as_uri(), "sha256": digest}
        mirror = (root / "mirror").as_uri() + "/"

        def got(label, mirrored, original):
            (root / "cache" / digest).unlink(missing_ok=True)
            for file, body in ((root / "mirror" / digest, mirrored), (root / "upstream" / "x.deb", original)):
                file.unlink(missing_ok=True)
                if body is not None:
                    file.write_bytes(body)
            try:
                return prepare.fetch(pin, root / "cache", mirror)
            except SystemExit as error:
                return str(error)

        check(got("mirror", b"good", None) == b"good", "the mirror copy is used when the original is gone")
        check(got("wrong", b"goop", b"good") == b"good", "a wrong byte in the mirror copy is refused for the original")
        check(got("missing", None, b"good") == b"good", "a file the mirror lacks comes from the original")
        check("pin mismatch" in got("both wrong", b"goop", None), "a wrong mirror byte with no original is refused")
        check("no source left" in got("neither", None, None), "no file anywhere stops the build")
        check(not (root / "cache" / digest).exists(), "refused bytes are not cached")

    listed = mirror_files.pinned()
    check(len({p["sha256"] for p in listed}) == len(listed), "each digest is mirrored once")
    check(all(p["name"] in mirror_files.licences() for p in listed), "every pinned package has a licence row")

    archive = release_tar({"gh_2.108.0_linux_arm64/bin/gh": b"binary", "gh_2.108.0_linux_arm64/LICENSE": b"MIT"})
    check(prepare.tar_members(archive) == {"bin/gh": b"binary", "LICENSE": b"MIT"},
          "a release archive loses its one top folder")
    for label, bad in (("two top folders", {"one/bin/gh": b"x", "two/LICENSE": b"y"}),
                       ("a file at the top", {"bin/gh": b"x", "gh_2.108.0/LICENSE": b"y"}),
                       ("a path with ..", {"gh_2.108.0/../bin/gh": b"x"})):
        try:
            prepare.tar_members(release_tar(bad))
            check(False, f"a release archive refuses {label}")
        except SystemExit as error:
            check("top folder" in str(error), f"a release archive refuses {label}")


if __name__ == "__main__":
    run()
