"""Stage the small command line tools (tools-pins.json) into the APK; prepare.py calls stage() once per ABI.

Executables become libwkt_<name>.so (only lib*.so files are unpacked and executable), a versioned library loses its
version suffix (libncursesw.so.6 -> libncursesw.so) and the names inside every file are rewritten to match.
No GPL or LGPL program ships (owner order). unzip is Android's own.
"""
import json
import pathlib
import posixpath
import re
import struct

HERE = pathlib.Path(__file__).resolve().parent
# sqlite3 is built here from the public domain source: the Termux program links GPL readline. prepare.py compiles it.
SQLITE = {"name": "sqlite-amalgamation", "version": "3.55.0",
          "url": "https://sqlite.org/2026/sqlite-amalgamation-3550000.zip",
          "sha256": "c3408626159420e3096ff78825648787eb92e3e1250ecbae1ea096cfeb1fd782"}
# .shell/.system would run a program and .load a library that the judged command text does not name
SQLITE_FLAGS = ("-DSQLITE_NOHAVE_SYSTEM", "-DSQLITE_OMIT_LOAD_EXTENSION", "-DSQLITE_ENABLE_FTS5")
ARCH = {"arm64-v8a": "aarch64", "x86_64": "x86_64"}
# libraries the app already ships: their names are in prepare.RENAMES
SHIPPED = frozenset({"libc++", "openssl", "c-ares", "libicu", "libsqlite", "zlib"})
# their names are links to wkguard-tool.sh, which refuses the arguments that start another program
GUARDED = ("rg", "fd", "fzf", "tmux", "zip")
# extra names that run the same file
ALIASES = {"xz": ("unxz", "xzcat"), "zstd": ("unzstd", "zstdcat")}


def plain(soname):
    """The name a library gets in the native library folder; never longer than the old one."""
    return re.sub(r"\.so(\.\d+)+$", ".so", soname)


def has_dynamic(data):
    phoff, = struct.unpack_from("<Q", data, 32)
    size, count = struct.unpack_from("<HH", data, 54)
    return any(struct.unpack_from("<I", data, phoff + i * size)[0] == 2 for i in range(count))


def content(files, links, path):
    for _ in range(8):
        if path in files:
            return files[path]
        path = posixpath.normpath(posixpath.join(posixpath.dirname(path), links[path]))
    raise SystemExit(f"tool file link loop: {path}")


def stage(abi, libs, package, rename):
    """package(pin) -> (files, links) of a .deb; rename(data, renames) -> data. Returns ({link: file}, licences, files written)."""
    pins = json.loads((HERE / "tools-pins.json").read_text())[ARCH[abi]]
    tools = pins["tools"]
    renames = {so: plain(so) for info in tools.values() for so, (owner, _) in info["libs"].items()
               if owner not in SHIPPED and plain(so) != so}
    opened, links, licences, written = {}, {}, {}, set()

    def deb(name):
        if name not in opened:
            opened[name] = package({"name": name, **pins["packages"][name]})
            for path, data in opened[name][0].items():
                if path.startswith("share/doc/") and path.rsplit("/", 1)[1].startswith(("copyright", "LICENSE", "COPYING")):
                    licences[f"{name}-{path.rsplit('/', 1)[1]}.txt"] = data
        return opened[name]

    def put(file, data):
        written.add(file)
        (libs / file).write_bytes(rename(data, renames) if has_dynamic(data) else data)

    for tool, info in sorted(tools.items()):
        for so, (owner, path) in info["libs"].items():
            if owner not in SHIPPED:
                put(plain(so), content(*deb(owner), path))
        for binary in info["bins"]:
            name = binary.rsplit("/", 1)[1]
            file = f"libwkt_{name.replace('-', '_')}.so"
            put(file, content(*deb(info["package"]), binary))
            links[f"bin/{name}"] = file
        for alias in ALIASES.get(tool, ()):
            links[f"bin/{alias}"] = links[f"bin/{tool}"]
    if "bin/ssh" in links:
        (libs / "libwkssh.so").write_bytes((HERE / "wkssh.sh").read_bytes())
        links["bin/ssh"] = "libwkssh.so"
        written.add("libwkssh.so")
    guarded = [name for name in GUARDED if f"bin/{name}" in links]
    if guarded:
        (libs / "libwkguard.sh.so").write_bytes((HERE / "wkguard-tool.sh").read_bytes())
        written.add("libwkguard.sh.so")
        links.update({f"bin/{name}": "libwkguard.sh.so" for name in guarded})
    return links, licences, sorted(written)
