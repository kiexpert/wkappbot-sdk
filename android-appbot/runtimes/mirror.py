"""Collects the files of the mirror release: the pinned Termux packages, their licences, sources and digests.

usage: mirror.py OUT_DIR [--cache DIR]

Publishing is not done here: a person reads the folder and creates a prerelease (never marked latest) with the tag in
pins.json's "mirror" address.
"""
import hashlib
import json
import pathlib
import sys

import mirror_tools
from prepare import HERE, TERMUX, asset_name, deb_members, fetch

SOURCES = {
    "nodejs-lts": "https://nodejs.org/dist/v{v}/node-v{v}.tar.xz",
    "libc++": "https://developer.android.com/ndk/downloads (LLVM libc++ from the NDK)",
    "openssl": "https://github.com/openssl/openssl/releases",
    "c-ares": "https://github.com/c-ares/c-ares/releases/tag/v{v}",
    "libicu": "https://github.com/unicode-org/icu/releases",
    "libsqlite": "https://sqlite.org/download.html",
    "zlib": "https://zlib.net/",
}


def package_texts(data):
    """Licence statements and shipped scripts of a .deb; build notes that merely mention the GPL are not read."""
    texts = {}
    for path, body in deb_members(data).items():
        inside = path[len(TERMUX):] if path.startswith(TERMUX) else path
        if mirror_tools.stated(inside) and not body.startswith(b"\x7fELF"):
            texts[inside] = body.decode("utf-8", "replace")
    return texts


def main():
    if len(sys.argv) == 1:
        import selftest
        selftest.run()
        return
    out = pathlib.Path(sys.argv[1]).resolve()
    cache = pathlib.Path(sys.argv[3]).resolve() if sys.argv[2:3] == ["--cache"] else out.parent / "runtime-downloads"
    out.mkdir(parents=True, exist_ok=True)
    cache.mkdir(parents=True, exist_ok=True)
    pins = json.loads((HERE / "pins.json").read_text())
    notes = [
        "# Android runtime packages (build input, not an app release)",
        "",
        "Unchanged binary packages from the Termux project (https://packages.termux.dev, built by the recipes at",
        "https://github.com/termux/termux-packages/tree/master/packages), kept because Termux removes old versions.",
        "The Android app build downloads them and accepts only the sha256 values pinned in",
        "android-appbot/runtimes/pins.json and tools-pins.json. Licence texts: licences.txt. Digests: SHA256SUMS.",
        "GPL and LGPL items and what goes beside them: GPL-ITEMS.md.",
        "",
        "| file | version | upstream source |",
        "|---|---|---|",
    ]
    sums, licences, listed, duties = [], {}, set(), {}
    for abi_pins in pins["abis"].values():
        for pin in abi_pins["debs"]:
            data = fetch(pin, cache, pins.get("mirror"))
            name = asset_name(pin)
            (out / name).write_bytes(data)
            sums.append(f"{hashlib.sha256(data).hexdigest()}  {name}")
            version = pin["version"].split(":")[-1].split("-")[0]
            if name not in listed:
                notes.append(f"| {name} | {pin['version']} | {SOURCES[pin['name']].format(v=version)} |")
                listed.add(name)
            for path, body in deb_members(data).items():
                if path.startswith(TERMUX + "share/doc/") and path.endswith(("copyright", "LICENSE")) and len(body) > 200:
                    licences[pin["name"]] = body
            item = mirror_tools.gpl_item(pin["name"], package_texts(data))
            if item:
                duties[pin["name"]] = item + ({"version": pin["version"]},)
    # The command line tools (tools-pins.json), each with its licence row and source address.
    table = mirror_tools.rows()
    tool_pins = json.loads((HERE / "tools-pins.json").read_text())
    covered = {(p["name"], p["version"]) for abi_pins in pins["abis"].values() for p in abi_pins["debs"]}
    notes += ["", "Command line tools:", "", "| file | version | source |", "|---|---|---|"]
    for arch in sorted(tool_pins):
        for tool, pin in sorted(tool_pins[arch]["packages"].items()):
            pin = {"name": tool, **pin}
            data = fetch(pin, cache)
            name = asset_name(pin)
            (out / name).write_bytes(data)
            sums.append(f"{hashlib.sha256(data).hexdigest()}  {name}")
            texts = package_texts(data) if name.endswith(".deb") else {}
            if (tool, pin["version"]) in covered:  # the same package as one of pins.json: listed and licensed above
                continue
            row, files = mirror_tools.row_for(tool, pin["version"], table)
            for file in files:
                licences[file] = (mirror_tools.LICENSES / "licenses" / file).read_bytes()
                texts[file] = licences[file].decode("utf-8", "replace")
            item = mirror_tools.gpl_item(tool, texts)
            if item:
                duties[tool] = item + (row,)
            if name not in listed:
                notes.append(f"| {name} | {pin['version']} | {row['source_archive_url']} |")
                listed.add(name)
    for file in sorted((mirror_tools.LICENSES / "licenses").glob("deps-*.txt")):
        licences[file.name] = file.read_bytes()
    licences["tools-NOTICE.txt"] = (mirror_tools.LICENSES / "NOTICE.txt").read_bytes()
    (out / "sources-tools.tsv").write_bytes((mirror_tools.LICENSES / "sources.tsv").read_bytes())
    found = ["# GPL and LGPL items in the mirrored files", ""]
    for tool, (_, where, what, beside, with_source, row) in sorted(duties.items()):
        found += [f"## {tool} {row['version']}", "", f"Found: {what}. In: {', '.join(where[:8])}", f"Ship beside it: {beside}.", ""]
        if with_source:
            source = fetch({"name": tool, "version": row["version"], "url": row["source_archive_url"],
                            "sha256": row["sha256_of_downloaded_archive"]}, cache)
            archive = row["source_archive_url"].rsplit("/", 1)[1]
            (out / archive).write_bytes(source)
            sums.append(f"{hashlib.sha256(source).hexdigest()}  {archive}")
    (out / "GPL-ITEMS.md").write_text("\n".join(found) + "\n", encoding="utf-8")
    print("\n".join(found))
    for file in sorted((HERE / "licenses").iterdir()):
        licences[file.name] = file.read_bytes()
    (out / "licences.txt").write_bytes(b"".join(f"\n===== {k} =====\n".encode() + v for k, v in sorted(licences.items())))
    (out / "NOTES.md").write_text("\n".join(notes) + "\n")
    for name in ("licences.txt", "GPL-ITEMS.md", "sources-tools.tsv"):
        sums.append(f"{hashlib.sha256((out / name).read_bytes()).hexdigest()}  {name}")
    (out / "SHA256SUMS").write_text("\n".join(sorted(set(sums))) + "\n")
    print(f"mirror files: {len(set(sums))} files in {out}")


if __name__ == "__main__":
    main()
