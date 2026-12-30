#!/usr/bin/env python3
"""Puts the files mirror.py collected on the mirror release, the one pins.json names.

usage: publish.py OUT_DIR [--dry-run]     (needs gh with a token; --dry-run only reads)
       publish.py                         (self-test on a stand-in, no network)

The release is a prerelease, never "latest". An asset that exists with other bytes stops the run before anything is
uploaded, nothing is ever replaced or deleted, and every asset is downloaded back and its digest compared.
When a pin moves, the tag in pins.json has to move with it: SHA256SUMS then differs and the run stops by design.
"""
import hashlib
import json
import pathlib
import re
import subprocess
import sys
import tempfile
import urllib.parse

HERE = pathlib.Path(__file__).resolve().parent
ADDRESS = re.compile(r"https://github\.com/([^/]+/[^/]+)/releases/download/([^/]+)/")


def digest(data):
    return hashlib.sha256(data).hexdigest()


class GitHub:
    """The release calls, all REST."""

    def __init__(self, repo):
        self.repo = repo

    def _call(self, *args, raw=False):
        done = subprocess.run(["gh", "api", *args], capture_output=True)
        if done.returncode != 0:
            if b"HTTP 404" in done.stderr:
                return None
            raise SystemExit("publish: GitHub refused: " + done.stderr.decode(errors="replace").strip()[:300])
        return done.stdout if raw else json.loads(done.stdout or b"null")

    def release(self, tag):
        return self._call(f"repos/{self.repo}/releases/tags/{tag}")

    def create(self, tag, notes):
        return self._call("--method", "POST", f"repos/{self.repo}/releases", "-f", f"tag_name={tag}",
                          "-f", "name=Android runtime packages (build input, not an app release)", "-f", f"body={notes}",
                          "-F", "prerelease=true", "-f", "make_latest=false")

    def assets(self, release):
        found, page = {}, 1
        while True:
            batch = self._call(f"repos/{self.repo}/releases/{release['id']}/assets?per_page=100&page={page}")
            found.update({a["name"]: a["id"] for a in batch})
            if len(batch) < 100:
                return found
            page += 1

    def download(self, asset_id):
        return self._call("-H", "Accept: application/octet-stream", f"repos/{self.repo}/releases/assets/{asset_id}", raw=True)

    def upload(self, release, name, path):
        url = f"https://uploads.github.com/repos/{self.repo}/releases/{release['id']}/assets?name={urllib.parse.quote(name)}"
        done = self._call("--method", "POST", url, "-H", "Content-Type: application/octet-stream", "--input", str(path))
        if done["name"] != name:
            raise SystemExit(f"publish: GitHub named the asset {done['name']} instead of {name}; the build would not find it")


def files_of(out):
    """name -> digest of every file to publish, checked against SHA256SUMS."""
    listed = dict(reversed(line.split("  ", 1)) for line in (out / "SHA256SUMS").read_text().splitlines())
    for name, want in listed.items():
        if digest((out / name).read_bytes()) != want:
            raise SystemExit(f"publish: {name} does not match SHA256SUMS")
    for name in ("SHA256SUMS", "NOTES.md"):
        listed[name] = digest((out / name).read_bytes())
    return listed


def stored(hub, name, asset_id):
    """The digest of an asset as GitHub serves it. One that is listed but cannot be read (an upload that died half way)
    stops the run by name; it is for a person to delete."""
    try:
        data = hub.download(asset_id)
    except SystemExit as error:
        data, why = None, f" ({error})"
    else:
        why = ""
    if data is None:
        raise SystemExit(f"publish: the asset {name} is listed but cannot be downloaded{why}; an unfinished upload? "
                         "Delete it by hand on the release and run again. Nothing is deleted here.")
    return digest(data)


def publish(out, tag, hub, dry_run, say=print):
    files = files_of(out)
    release = hub.release(tag)
    if release and not release.get("prerelease"):
        raise SystemExit(f"publish: the release {tag} is not a prerelease; not touched")
    there = hub.assets(release) if release else {}
    other = [name for name in sorted(files) if name in there and stored(hub, name, there[name]) != files[name]]
    if other:
        raise SystemExit("publish: these assets exist with other bytes, nothing was uploaded: " + ", ".join(other))
    missing = [name for name in sorted(files) if name not in there]
    say(f"release {tag}: {'exists' if release else 'would be created' if dry_run else 'is created'}; "
        f"{len(files) - len(missing)} assets already there with the same bytes, {len(missing)} to upload")
    if dry_run:
        for name in missing:
            say(f"  would upload {name} {files[name]}")
        say("dry run: nothing was created or uploaded")
        return missing
    release = release or hub.create(tag, (out / "NOTES.md").read_text())
    for name in missing:
        hub.upload(release, name, out / name)
    there = hub.assets(release)
    wrong = [name for name in sorted(files) if name not in there or stored(hub, name, there[name]) != files[name]]
    if wrong:
        raise SystemExit("publish: downloaded back and did not match: " + ", ".join(wrong))
    say(f"published and verified: {len(files)} assets")
    return missing


class StandIn:
    def __init__(self, assets=None, prerelease=True, corrupt=False):
        self.stored, self.corrupt, self.writes = dict(assets or {}), corrupt, []
        self.there = None if assets is None else {"id": 1, "prerelease": prerelease}

    def release(self, tag):
        return self.there

    def create(self, tag, notes):
        self.writes.append("create")
        self.there = {"id": 1, "prerelease": True}
        return self.there

    def assets(self, release):
        return {name: name for name in self.stored}

    def download(self, asset_id):
        return self.stored[asset_id]

    def upload(self, release, name, path):
        self.writes.append(name)
        self.stored[name] = path.read_bytes() + (b"!" if self.corrupt else b"")


def self_test():
    def check(ok, label):
        if not ok:
            raise SystemExit(f"FAIL: {label}")
        print(f"PASS: {label}")

    def refused(words, hub, out, label):
        try:
            publish(out, "t", hub, False, say=lambda _: None)
        except SystemExit as error:
            check(words in str(error), label)
        else:
            check(False, label)

    with tempfile.TemporaryDirectory() as folder:
        out = pathlib.Path(folder)
        (out / "a.deb").write_bytes(b"a")
        (out / "NOTES.md").write_text("notes")
        (out / "SHA256SUMS").write_text(f"{digest(b'a')}  a.deb\n")
        hub = StandIn()
        publish(out, "t", hub, True, say=lambda _: None)
        check(hub.writes == [], "a dry run writes nothing")
        publish(out, "t", hub, False, say=lambda _: None)
        check(hub.writes == ["create", "NOTES.md", "SHA256SUMS", "a.deb"], "a first run creates the release and uploads all")
        hub.writes = []
        publish(out, "t", hub, False, say=lambda _: None)
        check(hub.writes == [], "a second run uploads nothing")
        other = StandIn({"a.deb": b"b"})
        refused("other bytes", other, out, "an asset with other bytes stops the run")
        check(other.writes == [], "and nothing was uploaded")
        refused("a.deb is listed but cannot be downloaded", StandIn({"a.deb": None}), out, "a half-uploaded asset is named")
        refused("not a prerelease", StandIn({}, prerelease=False), out, "a full release is not touched")
        refused("did not match", StandIn(corrupt=True), out, "an upload that reads back differently fails")
        (out / "a.deb").write_bytes(b"changed")
        refused("SHA256SUMS", StandIn(), out, "a file that does not match its digest is not published")


def main():
    args = sys.argv[1:]
    if not args:
        return self_test()
    address = ADDRESS.fullmatch(json.loads((HERE / "pins.json").read_text())["mirror"])
    if not address:
        raise SystemExit("publish: pins.json's mirror address is not a release download address")
    publish(pathlib.Path(args[0]).resolve(), address.group(2), GitHub(address.group(1)), "--dry-run" in args[1:])


if __name__ == "__main__":
    main()
