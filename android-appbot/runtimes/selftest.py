"""Self-test of prepare.py's own work on small made-up inputs: no network, no NDK.

usage: selftest.py   (also what `prepare.py` without arguments runs)
"""
import hashlib
import pathlib
import struct
import sys
import tempfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import prepare  # noqa: E402
import tools  # noqa: E402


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


def run():
    check(tools.plain("libncursesw.so.6") == "libncursesw.so" and tools.plain("libbz2.so.1.0") == "libbz2.so"
          and tools.plain("libevent_core-2.1.so") == "libevent_core-2.1.so", "a versioned library loses only its version")
    names = dict.fromkeys(["jq", "git", "dig"])
    check(set(tools.selected(names, "arm64-v8a")) == {"jq"} and set(tools.selected(names, "x86_64")) == set(names),
          "the batch waiting for its notice stays out of the phone build")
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
    check(prepare.asset_name({"url": "https://x/openssl_1:4.1.1_aarch64.deb"}) == "openssl_1.4.1.1_aarch64.deb",
          "mirror asset names carry no colon")


if __name__ == "__main__":
    run()
