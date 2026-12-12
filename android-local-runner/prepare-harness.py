"""Extract only the release-pinned preflight hook; never install npm packages or run installers."""
import hashlib
import io
import pathlib
import sys
import tarfile
import urllib.request

URL = "https://registry.npmjs.org/wkappbot-code/-/wkappbot-code-1.0.19.tgz"
PACKAGE_SHA512 = "8afcdc625865a957ea17242e147e12b934e5b1744a0ec98b3ac6d4f6e88ab97a6ae1d151c80fac7b7abc3df3e49a0be9f10ec02259ad4b8017ff5b3e71064312"
HOOK_SHA256 = "69ab4b7b017459e330850530caea9a1b04aa9dbbf14030a3c685abf28e07d3b4"

with urllib.request.urlopen(URL, timeout=45) as response:
    package = response.read(24 * 1024 * 1024 + 1)
if len(package) > 24 * 1024 * 1024 or hashlib.sha512(package).hexdigest() != PACKAGE_SHA512:
    raise SystemExit("wkappbot-code package integrity check failed")
with tarfile.open(fileobj=io.BytesIO(package), mode="r:gz") as tgz:
    harness = tgz.extractfile("package/harness/wk-harness-min.tar.gz").read()
with tarfile.open(fileobj=io.BytesIO(harness), mode="r:gz") as tgz:
    hook = tgz.extractfile("./tools/wkharness-lite.sh").read()
if hashlib.sha256(hook).hexdigest() != HOOK_SHA256:
    raise SystemExit("wkappbot-code hook integrity check failed")
target = pathlib.Path(sys.argv[1])
target.mkdir(parents=True, exist_ok=True)
(target / "wkharness-lite.sh").write_bytes(hook)
print("PASS: pinned wkappbot-code 1.0.19 shell guard integrity")
