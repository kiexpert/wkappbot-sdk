"""Stage the on-phone Python and Node runtimes for the APK: pinned downloads only, every file checked by sha256.

usage: prepare.py OUT_DIR SDK_DIR [--cache DIR]     (no arguments: the self-test, selftest.py)

Writes
  OUT/arm64/jniLibs/arm64-v8a/lib*.so    executables and libraries (every build type)
  OUT/x86_64/jniLibs/x86_64/lib*.so      the same for x86_64 (debug builds, for the emulator)
  OUT/assets/runtimes/                   the Python stdlib, the link table and the licence texts

Android only lets an app execute code from its native library folder, and only extracts files named lib*.so there, so
every binary is renamed to that shape. For Python, `index.json` lists the module names it asks for (the app makes those
as symlinks into the native library folder); the CPython files themselves are unchanged. The Termux files ARE changed:
the library names and run path recorded inside them are rewritten, Node's c-ares entry points at our guard library,
and ICU's locale data is reduced (rename_dynamic, trim_icu).
"""
import argparse
import hashlib
import io
import json
import pathlib
import re
import shutil
import struct
import subprocess
import sys
import tarfile
import urllib.request
import zipfile

import tools

HERE = pathlib.Path(__file__).resolve().parent
TERMUX = "data/data/com.termux/files/usr/"
LIMIT = 80 * 1024 * 1024
mirror_missing = False  # one missing file means no mirror: do not ask it for the other thirteen

# Left out on purpose: each of these reads other processes or calls arbitrary native code, which would go round the
# command gate (see RuntimePolicy.kt). The rest is test code. _posixsubprocess is in although python3 starts no program:
# subprocess and asyncio import it, and the launcher refuses the start itself (wkpython.c, wkfs.c).
DROPPED_EXTENSIONS = ("_ctypes", "_ctypes_test", "_remote_debugging", "_test", "_xx", "xx")
DROPPED_STDLIB = ("test", "idlelib", "tkinter", "turtledemo", "ensurepip", "pydoc_data", "lib-dynload", "__phello__",
                  "site-packages")

# Termux file -> the name it gets in jniLibs.
NODE_FILES = {
    "nodejs-lts": [("bin/node", "libwknode.so")],
    "libc++": [("lib/libc++_shared.so", "libwkcxx.so")],
    "openssl": [("lib/libcrypto.so.4", "libwkcry.so"), ("lib/libssl.so.4", "libwkssl.so")],
    "c-ares": [("lib/libcares.so", "libwkca.so")],
    "libicu": [("lib/libicui18n.so.79.1", "libwkiin.so"), ("lib/libicuuc.so.79.1", "libwkiuc.so"),
               ("lib/libicudata.so.79.1", "libwkidt.so")],
    "libsqlite": [("lib/libsqlite3.so.3.55.0", "libwksql.so")],
    "zlib": [("lib/libz.so.1.4", "libwkz.so")],
}
# The names inside the files (never longer than the old ones, so they are overwritten in place). Node's c-ares entry
# becomes our guard library, which depends on c-ares itself: node cannot be loaded without the guard.
RENAMES = {
    "libz.so.1": "libwkz.so", "libsqlite3.so": "libwksql.so", "libcrypto.so.4": "libwkcry.so",
    "libssl.so.4": "libwkssl.so", "libicui18n.so.79": "libwkiin.so", "libicuuc.so.79": "libwkiuc.so",
    "libicudata.so.79": "libwkidt.so", "libc++_shared.so": "libwkcxx.so", "libcares.so": "libwkca.so",
}
TERMUX_RUNPATH = "/data/data/com.termux/files/usr/lib"
# Locale data Node's Intl keeps: English and Korean besides the root rules.
ICU_LOCALES = ("en", "ko", "root", "res", "tzd", "und", "icu")


def rename_dynamic(data, renames):
    """Rewrites whole strings of the ELF's dynamic string table (needed names, soname, version files, run path)."""
    blob = bytearray(data)
    phoff, = struct.unpack_from("<Q", blob, 32)
    size, count = struct.unpack_from("<HH", blob, 54)
    loads, tags = [], {}
    for i in range(count):
        kind, _, off, va, _, filesz, _, _ = struct.unpack_from("<IIQQQQQQ", blob, phoff + i * size)
        if kind == 1:
            loads.append((va, off, filesz))
        if kind == 2:
            for at in range(off, off + filesz, 16):
                tag, value = struct.unpack_from("<QQ", blob, at)
                if tag == 0:
                    break
                tags.setdefault(tag, value)
    start = next(off + tags[5] - va for va, off, filesz in loads if va <= tags[5] < va + filesz)
    end = start + tags[10]
    done = set()
    at = start + 1
    while at < end:
        stop = blob.index(0, at)
        text = blob[at:stop].decode("latin-1")
        new = renames.get(text)
        if new is None and text.startswith(TERMUX_RUNPATH):
            new = "$ORIGIN"
        if new is not None:
            if len(new) > len(text):
                raise SystemExit(f"cannot rename {text} to the longer {new}")
            blob[at:stop] = new.encode() + bytes(len(text) - len(new))
            done.add(text)
        at = stop + 1
    return bytes(blob), done


def trim_icu(library):
    """Takes ICU's data package out of libicudata and keeps only the locales of ICU_LOCALES."""
    at = library.find(b"\xda\x27")
    if at < 2 or library[at + 10:at + 14] != b"CmnD":
        raise SystemExit("ICU data package not found")
    # the package is the library's read-only data section: that section's end is the end of the last item
    shoff, = struct.unpack_from("<Q", library, 40)
    shsize, shcount = struct.unpack_from("<HH", library, 58)
    end = next(off + size for _, _, _, _, off, size in
               (struct.unpack_from("<IIQQQQ", library, shoff + i * shsize) for i in range(shcount))
               if off <= at - 2 < off + size)
    package = library[at - 2:end]
    header, = struct.unpack_from("<H", package, 0)
    toc = package[header:]
    count, = struct.unpack_from("<I", toc, 0)
    entries = [struct.unpack_from("<II", toc, 4 + 8 * i) for i in range(count)]
    names = [toc[n:toc.index(0, n)] for n, _ in entries]
    starts = [d for _, d in entries]
    locale = re.compile(rb"^icudt\d+l/(?:(?:coll|curr|lang|region|zone|unit|rbnf|brkitr|translit)/)?([a-z]{2,3})(?:_\w*)?\.res$")
    keep = []
    for i, name in enumerate(names):
        match = locale.match(name)
        if match and match.group(1).decode() not in ICU_LOCALES and not name.endswith((b"res_index.res", b"pool.res")):
            continue
        keep.append((name, toc[starts[i]:starts[i + 1] if i + 1 < count else len(toc)]))
    at = 4 + 8 * len(keep)
    name_at = []
    for name, _ in keep:
        name_at.append(at)
        at += len(name) + 1
    data_at = []
    at = (at + 15) & ~15
    for _, body in keep:
        data_at.append(at)
        at += (len(body) + 15) & ~15
    out = bytearray(at)
    struct.pack_into("<I", out, 0, len(keep))
    for i, (name, body) in enumerate(keep):
        struct.pack_into("<II", out, 4 + 8 * i, name_at[i], data_at[i])
        out[name_at[i]:name_at[i] + len(name)] = name
        out[data_at[i]:data_at[i] + len(body)] = body
    return package[:header] + bytes(out)


def asset_name(pin):
    """The file's name in the mirror release (GitHub does not keep ':' in asset names)."""
    return pin["url"].rsplit("/", 1)[1].replace(":", ".")


def download(pin, mirror):
    """Termux keeps only its newest packages, so those are also mirrored; the digest decides what is accepted."""
    global mirror_missing
    sources = [pin["url"]]
    if mirror and pin["url"].endswith(".deb") and not mirror_missing:
        sources.insert(0, mirror + asset_name(pin))
    for url in sources:
        try:
            with urllib.request.urlopen(url, timeout=180) as response:
                return response.read(LIMIT + 1)
        except OSError as error:
            if url != pin["url"]:
                mirror_missing = True
                print(f"runtime mirror not available ({error}): using the original addresses")
            else:
                print(f"runtime download failed: {url}: {error}")
    raise SystemExit(f"no source left for {pin['name']} {pin['version']}")


def fetch(pin, cache, mirror=None):
    target = cache / pin["sha256"]
    data = target.read_bytes() if target.exists() else download(pin, mirror)
    if len(data) > LIMIT or hashlib.sha256(data).hexdigest() != pin["sha256"]:
        raise SystemExit(f"runtime pin mismatch: {pin['name']} {pin['version']} ({pin['url']})")
    target.write_bytes(data)
    return data


def route_subprocess(stdlib):
    """python3 starts no program: subprocess and asyncio.subprocess ask the app instead (_wkproc.py)."""
    for module, names in (("subprocess.py", "Popen"),
                          ("asyncio/subprocess.py", "create_subprocess_exec, create_subprocess_shell")):
        at = f"lib/python3.14/{module}"
        stdlib[at] += f"\n\nfrom _wkproc import {names}  # on the phone programs start only through the app\n".encode()
    stdlib["lib/python3.14/_wkproc.py"] = (HERE / "_wkproc.py").read_bytes()


def deb_members(data, links=False):
    """The files of a .deb's data.tar, by path (no extraction to disk, so no path can escape)."""
    if data[:8] != b"!<arch>\n":
        raise SystemExit("not a deb archive")
    at = 8
    while at + 60 <= len(data):
        name = data[at:at + 16].decode().strip().rstrip("/")
        size = int(data[at + 48:at + 58])
        if name.startswith("data.tar"):
            with tarfile.open(fileobj=io.BytesIO(data[at + 60:at + 60 + size])) as tar:
                files = {m.name.lstrip("./"): tar.extractfile(m).read() for m in tar.getmembers() if m.isfile()}
                if not links:
                    return files
                return files, {m.name.lstrip("./"): m.linkname for m in tar.getmembers() if m.issym()}
        at += 60 + size + (size & 1)
    raise SystemExit("deb without data.tar")


def tar_members(data):
    """The files of a release .tar.gz by path, its one top folder removed (no extraction to disk, so no path escapes)."""
    try:
        with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as tar:
            files = {}
            for m in tar.getmembers():
                name = m.name.lstrip("./")
                if m.isfile() and name and ".." not in name.split("/"):
                    files[name] = tar.extractfile(m).read()
    except (tarfile.TarError, EOFError, OSError):
        raise SystemExit("not a tar.gz archive")
    tops = {name.split("/", 1)[0] for name in files}
    if len(tops) != 1 or any("/" not in name for name in files):
        raise SystemExit("tar.gz archive without a single top folder")
    top = tops.pop() + "/"
    return {name[len(top):]: body for name, body in files.items()}


def clang(ndk, triple):
    hosts = sorted((pathlib.Path(ndk) / "toolchains/llvm/prebuilt").iterdir())
    return hosts[0] / "bin" / f"{triple}24-clang"


def write_zip(path, entries):
    """Deterministic: the same input gives the same bytes, so the APK and the unpack stamp do not churn."""
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
        for name in sorted(entries):
            info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(info, entries[name])


def pinned_ndk(sdk, version):
    """The pinned NDK under SDK/ndk, installed with the SDK's own sdkmanager when it is not there yet."""
    ndk = pathlib.Path(sdk) / "ndk" / version
    if not (ndk / "toolchains/llvm/prebuilt").is_dir():
        managers = sorted(pathlib.Path(sdk).glob("cmdline-tools/*/bin/sdkmanager*"))
        if not managers:
            raise SystemExit(f"NDK {version} is missing and there is no sdkmanager: install 'ndk;{version}'")
        subprocess.run([str(managers[-1]), f"--sdk_root={sdk}", "--install", f"ndk;{version}"], input=b"y\n" * 20, check=True)
    return ndk


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("out")
    ap.add_argument("sdk")
    ap.add_argument("--cache")
    if len(sys.argv) == 1:
        # the repository's script self-test runs every changed script bare
        import selftest
        selftest.run()
        return
    args = ap.parse_args()
    out = pathlib.Path(args.out).resolve()
    cache = pathlib.Path(args.cache).resolve() if args.cache else out.parent / "runtime-downloads"
    cache.mkdir(parents=True, exist_ok=True)
    shutil.rmtree(out, ignore_errors=True)
    assets = out / "assets/runtimes"
    (assets / "licenses").mkdir(parents=True)
    pins = json.loads((HERE / "pins.json").read_text())
    ndk = pinned_ndk(args.sdk, pins["ndk"])
    stdlib, licences, index = {}, {}, {"python": pins["pythonVersion"], "node": pins["nodeVersion"], "abis": {}, "tools": {}, "toolFiles": {}}

    for abi, abi_pins in pins["abis"].items():
        libs = out / ("arm64" if abi == "arm64-v8a" else abi) / "jniLibs" / abi
        libs.mkdir(parents=True)
        links = {}

        build = out / "build" / abi
        build.mkdir(parents=True)
        with tarfile.open(fileobj=io.BytesIO(fetch(abi_pins["python"], cache))) as tar:
            for m in tar.getmembers():
                name = m.name.removeprefix("./")
                if not m.isfile() or not name.startswith("prefix/") or ".." in name.split("/"):
                    continue
                rel = name.removeprefix("prefix/")
                data = None
                if rel.startswith("include/"):
                    target = build / rel
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(tar.extractfile(m).read())
                elif rel.startswith("lib/python3.14/lib-dynload/"):
                    file = rel.rsplit("/", 1)[1]
                    module = file.split(".")[0]
                    if not module.startswith(DROPPED_EXTENSIONS):
                        safe = f"libwkpyd_{module}.so"
                        (libs / safe).write_bytes(tar.extractfile(m).read())
                        links[f"lib/python3.14/lib-dynload/{file}"] = safe
                elif rel.startswith("lib/python3.14/"):
                    inner = rel.removeprefix("lib/python3.14/")
                    top = inner.split("/")[0]
                    if top not in DROPPED_STDLIB and not top.startswith("config-") and "__pycache__" not in inner:
                        data = tar.extractfile(m).read()
                        stdlib[f"lib/python3.14/{inner}"] = data
                        if inner == "LICENSE.txt":
                            licences["cpython-LICENSE.txt"] = data
                elif rel.startswith("lib/") and rel.count("/") == 1 and rel.endswith(".so"):
                    # libpython and its own private libssl/libcrypto/libsqlite (already named lib*.so). The other
                    # copies are aliases of the *_python ones that the extensions do not load.
                    file = rel.rsplit("/", 1)[1]
                    if file in ("libpython3.14.so", "libcrypto_python.so", "libssl_python.so", "libsqlite3_python.so"):
                        (libs / file).write_bytes(tar.extractfile(m).read())
        route_subprocess(stdlib)
        boot = json.dumps((HERE / "node-boot.js").read_text(), ensure_ascii=True)
        (build / "wkboot.h").write_text(f"#define WK_NODE_BOOT {boot}\n")
        notes = {}
        for pin in abi_pins["debs"]:
            members = deb_members(fetch(pin, cache, pins.get("mirror")))
            for source, packaged in NODE_FILES[pin["name"]]:
                data = members[TERMUX + source]
                if pin["name"] == "libicu" and packaged == "libwkidt.so":
                    notes["icu"] = trim_icu(data)
                    continue
                renames = dict(RENAMES)
                if packaged == "libwknode.so":
                    renames["libcares.so"] = "libwkgrd.so"
                data, done = rename_dynamic(data, renames)
                if packaged == "libwknode.so" and "libcares.so" not in done:
                    raise SystemExit("node does not load c-ares any more: the guard has nothing to hang on")
                (libs / packaged).write_bytes(data)
            for path, data in members.items():
                if path.startswith(TERMUX + "share/doc/") and path.endswith(("copyright", "LICENSE")) and len(data) > 200:
                    licences[f"{pin['name']}-{path.rsplit('/', 1)[1]}.txt"] = data

        def package(pin):
            # A Termux .deb (files under its usr folder) or a release .tar.gz with one top folder (gh, files under it).
            if pin["url"].endswith(".tar.gz"):
                return tar_members(fetch(pin, cache)), {}
            files, linked = deb_members(fetch(pin, cache), links=True)
            return ({n[len(TERMUX):]: d for n, d in files.items() if n.startswith(TERMUX)},
                    {n[len(TERMUX):]: d for n, d in linked.items() if n.startswith(TERMUX)})

        index["tools"][abi], tool_licences, index["toolFiles"][abi] = tools.stage(
            abi, libs, package, lambda data, renames: rename_dynamic(data, {**RENAMES, **renames})[0])
        licences.update(tool_licences)
        with zipfile.ZipFile(io.BytesIO(fetch(tools.SQLITE, cache))) as source:
            for member in ("sqlite3.c", "shell.c", "sqlite3.h", "sqlite3ext.h"):
                (build / member).write_bytes(source.read(f"sqlite-amalgamation-3550000/{member}"))
        subprocess.run([str(clang(ndk, abi_pins["triple"])), "-O2", "-fPIE", "-pie", "-Wl,-z,max-page-size=16384",
                        *tools.SQLITE_FLAGS, str(build / "shell.c"), str(build / "sqlite3.c"), "-o",
                        str(libs / "libwkt_sqlite3.so"), "-lm", "-ldl"], check=True)
        index["tools"][abi]["bin/sqlite3"] = "libwkt_sqlite3.so"
        index["toolFiles"][abi].append("libwkt_sqlite3.so")

        cc = [str(clang(ndk, abi_pins["triple"])), "-O2", "-Wall", "-Werror", "-Wl,-z,max-page-size=16384",
              f"-I{build}", f"-I{HERE}"]
        (build / "icu.dat").write_bytes(notes["icu"])
        (build / "icu.S").write_text('.section .rodata\n.balign 16\n.globl icudt79_dat\n.type icudt79_dat,%object\n'
                                     f'icudt79_dat:\n.incbin "{build}/icu.dat"\n.size icudt79_dat, . - icudt79_dat\n')
        subprocess.run(cc + ["-shared", "-nostdlib", str(build / "icu.S"), "-Wl,-soname,libwkidt.so",
                             "-o", str(libs / "libwkidt.so")], check=True)
        sources = [str(HERE / "wkfs.c"), str(HERE / "wkplaces.c")]
        subprocess.run(cc + ["-shared", "-fPIC", str(HERE / "wkguard.c"), *sources, "-Wl,-soname,libwkgrd.so",
                             "-Wl,-z,global", "-o", str(libs / "libwkgrd.so"), f"-L{libs}", "-Wl,--no-as-needed",
                             "-l:libwkca.so", "-ldl", "-Wl,-rpath,$ORIGIN"], check=True)
        subprocess.run(cc + ["-fPIE", "-pie", f"-I{build}/include/python3.14", str(HERE / "wkpython.c"), *sources,
                             "-Wl,--export-dynamic", "-o", str(libs / "libwkpython.so"), f"-L{libs}", "-lpython3.14",
                             "-ldl", "-Wl,-rpath,$ORIGIN"], check=True)
        subprocess.run(cc + ["-fPIE", "-pie", str(HERE / "wkjudge.c"), "-o", str(libs / "libwkjudge.so")], check=True)
        subprocess.run(cc + ["-fPIE", "-pie", str(HERE / "wkcli.c"), "-o", str(libs / "libwkcli.so")], check=True)
        # the same client again as `wkhippo` (HippoBroker.kt): its own name and socket variable, bundled like a small tool
        subprocess.run(cc + ["-fPIE", "-pie", '-DWKCLI_NAME="wkhippo"', '-DWKCLI_ENV="WKHIPPO_SOCKET"',
                             '-DWKCLI_TOKEN="WKHIPPO_TOKEN"',
                             str(HERE / "wkcli.c"), "-o", str(libs / "libwkhippo.so")], check=True)
        index["tools"][abi]["bin/wkhippo"] = "libwkhippo.so"
        index["toolFiles"][abi].append("libwkhippo.so")
        subprocess.run(cc + ["-fPIE", "-pie", str(HERE / "wknode.c"), str(HERE / "wkplaces.c"),
                             "-o", str(libs / "libwknode_run.so")], check=True)
        index["abis"][abi] = links

    for file in (HERE / "licenses").iterdir():
        licences[file.name] = file.read_bytes()
    # most of the tools' packages carry no licence text: the files read from their sources ship with the app
    for file in (HERE / "licenses-tools" / "licenses").iterdir():
        licences[f"tools-{file.name}"] = file.read_bytes()
    licences["tools-NOTICE.txt"] = (HERE / "licenses-tools" / "NOTICE.txt").read_bytes()
    write_zip(assets / "python-stdlib.zip", stdlib)
    write_zip(assets / "licenses/all.zip", licences)
    index["stamp"] = hashlib.sha256((assets / "python-stdlib.zip").read_bytes()
                                    + json.dumps(index, sort_keys=True).encode()).hexdigest()[:16]
    (assets / "index.json").write_text(json.dumps(index, indent=1, sort_keys=True))
    shutil.rmtree(out / "build")
    for abi in pins["abis"]:
        folder = out / ("arm64" if abi == "arm64-v8a" else abi) / "jniLibs" / abi
        size = sum(f.stat().st_size for f in folder.iterdir())
        print(f"runtimes {abi}: {len(list(folder.iterdir()))} native files, {size} bytes unpacked")
    print(f"runtimes assets: {sum(f.stat().st_size for f in assets.rglob('*') if f.is_file())} bytes")


if __name__ == "__main__":
    sys.exit(main())
