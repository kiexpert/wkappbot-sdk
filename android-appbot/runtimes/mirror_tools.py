"""The tool packages of the mirror (tools-pins.json): their licence rows, source addresses and GPL or LGPL duties.

A package without a licence row for its pinned version, without a source address or without its licence texts stops the
collection, and so does GPL or LGPL text for which no duty is written down here.
"""
import pathlib
import re

HERE = pathlib.Path(__file__).resolve().parent
LICENSES = HERE / "licenses-tools"
GPL = re.compile(r"GNU (Lesser |Library )?General Public License|\bL?GPL\b|\bL?GPL-?v?[23]")
# package -> (what was found, what must go out beside the package, whether that includes its source archive)
DUTIES = {
    "xz-utils": ("GPL-2.0-or-later shell scripts (xzdiff, xzgrep, xzless, xzmore) are inside the package; the app ships only xz",
                 "the GPL text and the xz source archive, beside the package", True),
    "liblzma": ("GPL and LGPL texts of other parts of the xz source; the library is 0BSD", "the licence texts", False),
    "krb5": ("one file is offered under BSD or GPL; BSD is taken", "the NOTICE file", False),
    "less": ("offered under the Less License or GPL-3.0; the Less License is taken", "the Less License text", False),
    "zstd": ("offered under BSD or GPL-2.0; BSD is taken", "the BSD licence text", False),
    "nodejs-lts": ("GPL text, with its exceptions, for build scripts of the Node source tree", "the copyright file", False),
    "openssh": ("its LICENCE only states that it contains no GPL code", "the LICENCE text", False),
}


def rows():
    lines = (LICENSES / "sources.tsv").read_text(encoding="utf-8").splitlines()
    names = lines[0].split("\t")
    return [dict(zip(names, line.split("\t"))) for line in lines[1:] if line.strip()]


def row_for(name, version, table):
    """The row of this package at its pinned version (with or without the Termux revision and epoch)."""
    plain = version.split(":")[-1]
    accepted = {version, plain, plain.rsplit("-", 1)[0]}
    found = [r for r in table if r["package"] == name and r["version"] in accepted]
    if len(found) != 1:
        raise SystemExit(f"mirror: no licence row for {name} {version} in licenses-tools/sources.tsv")
    row = found[0]
    address = row.get("source_archive_url", "")
    if not address.startswith("https://") or address.endswith(".deb"):  # a binary package is not a source
        raise SystemExit(f"mirror: no source address for {name} {version}")
    files = [f.strip() for f in row.get("licence_files_written", "").split(",") if f.strip()]
    missing = [f for f in files if not (LICENSES / "licenses" / f).is_file()]
    if not files or missing:
        raise SystemExit(f"mirror: licence text missing for {name} {version}: {missing or 'none listed'}")
    return row, files


def stated(path):
    """A file of a package that states a licence, or a program or script it carries."""
    base = path.rsplit("/", 1)[-1].upper()
    return path.startswith(("bin/", "libexec/")) or (
        path.startswith("share/doc/") and base.startswith(("COPYRIGHT", "COPYING", "LICENSE", "LICENCE", "NOTICE")))


def gpl_item(name, texts):
    """The duty for [name] when any of [texts] ({where: text}) speaks of the GPL or LGPL, else None."""
    where = sorted(k for k, v in texts.items() if GPL.search(v))
    if not where:
        return None
    if name not in DUTIES or not DUTIES[name][0]:
        raise SystemExit(f"mirror: {name} holds GPL or LGPL text ({', '.join(where[:4])}) and no duty is written for it")
    return (name, where) + DUTIES[name]
