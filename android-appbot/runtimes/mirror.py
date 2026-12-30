"""Collects the files of the mirror release: every pinned download, named by its sha256, with licences and sources.

usage: mirror.py OUT_DIR [--cache DIR]
       mirror.py                        (self-test, no network)

The build takes each file from pins.json's "mirror" address first and from its own address second, and accepts only
the pinned sha256. Publishing is not done here (android-appbot-build.yml, job publish-build-packages).
"""
import json
import pathlib
import sys

import tools
from prepare import HERE, fetch


def pinned():
    """Every download the build pins, once per digest, in a stable order."""
    pins = json.loads((HERE / "pins.json").read_text())
    found = []
    for abi in pins["abis"].values():
        found += [abi["python"]] + abi["debs"]
    for abi in json.loads((HERE / "tools-pins.json").read_text()).values():
        found += [{"name": name, **pin} for name, pin in abi["packages"].items()]
    found.append(tools.SQLITE)
    unique = {}
    for pin in found:
        unique.setdefault(pin["sha256"], pin)
    return sorted(unique.values(), key=lambda pin: (pin["name"], pin["url"]))


def licences():
    """package -> (licence, note), from mirror-licences.tsv."""
    rows = {}
    for line in (HERE / "mirror-licences.tsv").read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#"):
            name, licence, note = (line.split("\t") + [""])[:3]
            rows[name] = (licence, note)
    return rows


def main():
    if len(sys.argv) == 1:
        import selftest
        selftest.run()
        return
    out = pathlib.Path(sys.argv[1]).resolve()
    cache = pathlib.Path(sys.argv[3]).resolve() if sys.argv[2:3] == ["--cache"] else out.parent / "runtime-downloads"
    out.mkdir(parents=True, exist_ok=True)
    cache.mkdir(parents=True, exist_ok=True)
    known = licences()
    notes = [
        "# Android build packages (build input, not an app release)",
        "",
        "Unchanged packages from their projects (the Termux packages are built by the recipes at",
        "https://github.com/termux/termux-packages/tree/master/packages), kept because old versions are removed upstream.",
        "Each file is named by its sha256. Licence texts: licences.txt.",
        "",
        "| sha256 | package | version | licence | upstream file |",
        "|---|---|---|---|---|",
    ]
    for pin in pinned():
        if pin["name"] not in known:
            raise SystemExit(f"no licence row in mirror-licences.tsv for {pin['name']}")
        (out / pin["sha256"]).write_bytes(fetch(pin, cache))
        licence, note = known[pin["name"]]
        notes.append(f"| {pin['sha256']} | {pin['name']} | {pin['version']} | {licence}{'. ' + note if note else ''} | {pin['url']} |")
    texts = []
    for folder in (HERE / "licenses", HERE / "licenses-tools" / "licenses"):
        for file in sorted(folder.iterdir()):
            texts.append(f"\n===== {file.name} =====\n".encode() + file.read_bytes())
    (out / "licences.txt").write_bytes(b"".join(texts))
    (out / "NOTES.md").write_text("\n".join(notes) + "\n", encoding="utf-8")
    print(f"mirror files: {len(pinned())} packages in {out}")


if __name__ == "__main__":
    main()
