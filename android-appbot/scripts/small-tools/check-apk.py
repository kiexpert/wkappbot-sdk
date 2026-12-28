"""Check the arm64 tool files inside an APK with readelf, and print the APK size without x86_64 with and without them.

usage: check-apk.py APK      (needs binutils readelf)
       check-apk.py          (self-check, no APK)
"""
import json
import pathlib
import re
import subprocess
import sys
import tempfile
import zipfile

ABI = "arm64-v8a"
SYSTEM = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so"}


def problems(header, dynamic, present):
    """The faults of one ELF file, from `readelf -h` and `readelf -d` text."""
    found = []
    if "AArch64" not in header:
        found.append("not an AArch64 file")
    found += [f"needs {so}, which is not there" for so in re.findall(r"\(NEEDED\).*\[(.+?)\]", dynamic)
              if so not in present | SYSTEM]
    found += [f"run path {path}" for path in re.findall(r"\((?:RPATH|RUNPATH)\).*\[(.+?)\]", dynamic) if "com.termux" in path]
    return found


def main(apk):
    with zipfile.ZipFile(apk) as z, tempfile.TemporaryDirectory() as tmp:
        index = json.loads(z.read("assets/runtimes/index.json"))
        entries = {e.filename: e for e in z.infolist()}
        present = {n.rsplit("/", 1)[1] for n in entries if n.startswith(f"lib/{ABI}/")}
        bad = elves = 0
        for name in index["toolFiles"][ABI]:
            data = z.read(f"lib/{ABI}/{name}")
            if data[:4] != b"\x7fELF":
                continue
            elves += 1
            file = pathlib.Path(tmp) / name
            file.write_bytes(data)
            read = lambda flag: subprocess.run(["readelf", flag, "-W", str(file)], capture_output=True, text=True,
                                               check=True).stdout
            for fault in problems(read("-h"), read("-d"), present):
                bad += 1
                print(f"FAIL {name}: {fault}")
        print(f"RESULT readelf {ABI}: {elves} tool files read, {bad} faults")
        without = sum(e.compress_size for n, e in entries.items() if not n.startswith("lib/x86_64/"))
        added = sum(entries[f"lib/{ABI}/{n}"].compress_size for n in index["toolFiles"][ABI])
        kube = entries[f"lib/{ABI}/libwkt_kubectl.so"].compress_size
        print(f"MEASURE APK without x86_64: before {without - added} bytes, after {without} bytes, "
              f"tools add {added} (kubectl {kube}); licence texts are not subtracted")
        return 1 if bad or not elves else 0


def selftest():
    header, dynamic = "  Machine: AArch64", " 0x1 (NEEDED) Shared library: [libc.so]\n 0x1d (RUNPATH) Library runpath: [$ORIGIN]"
    assert problems(header, dynamic, set()) == []
    assert len(problems("Machine: X86-64", dynamic.replace("libc.so", "libx.so"), set())) == 2
    print("PASS: readelf rows are read")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]) if len(sys.argv) > 1 else selftest())
