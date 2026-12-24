"""Collects the files of the mirror release: the pinned Termux packages, their licences, sources and digests.

usage: mirror.py OUT_DIR [--cache DIR]

Publishing is not done here: a person reads the folder and creates a prerelease (never marked latest) with the tag in
pins.json's "mirror" address.
"""
import hashlib
import json
import pathlib
import sys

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


def main():
    if len(sys.argv) == 1:
        print("SKIP: mirror.py needs OUT_DIR")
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
        "android-appbot/runtimes/pins.json. Licence texts: licences.txt. Digests: SHA256SUMS.",
        "",
        "| file | version | upstream source |",
        "|---|---|---|",
    ]
    sums, licences, listed = [], {}, set()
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
    for file in sorted((HERE / "licenses").iterdir()):
        licences[file.name] = file.read_bytes()
    (out / "licences.txt").write_bytes(b"".join(f"\n===== {k} =====\n".encode() + v for k, v in sorted(licences.items())))
    (out / "SHA256SUMS").write_text("\n".join(sorted(sums)) + "\n")
    (out / "NOTES.md").write_text("\n".join(notes) + "\n")
    print(f"mirror files: {len(sums)} packages in {out}")


if __name__ == "__main__":
    main()
