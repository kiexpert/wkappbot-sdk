"""Extract only the release-pinned preflight hook and the reader it loads; never install npm packages or run installers.

The hook sources wkharness-lite-gate.sh from beside itself. Without that file it reads only the first 2000 bytes.
"""
import hashlib
import io
import pathlib
import sys
import tarfile
import urllib.request

URL = "https://registry.npmjs.org/wkappbot-code/-/wkappbot-code-1.2.10.tgz"
PACKAGE_SHA512 = "6a95b6b4065616efa06e5a24234aa8784f01212f4f8ab593a27adcbd196cdbc8acad1af082b874d0404f4d211e30a9c7d6f7da2e93dfffcc2962c5303391d2f3"
HOOK_SHA256 = "49abade4034aec9bad6c773cd5ff62ee198e26681764a0733a3fbd12753fff5e"
COMPANION_SHA256 = "3bd9eb5cf81c418e063b51a97d02c7e147f36c3b6727b023d9016b87b7292bfa"

with urllib.request.urlopen(URL, timeout=45) as response:
    package = response.read(24 * 1024 * 1024 + 1)
if len(package) > 24 * 1024 * 1024 or hashlib.sha512(package).hexdigest() != PACKAGE_SHA512:
    raise SystemExit("wkappbot-code package integrity check failed")
with tarfile.open(fileobj=io.BytesIO(package), mode="r:gz") as tgz:
    harness = tgz.extractfile("package/harness/wk-harness-min.tar.gz").read()
with tarfile.open(fileobj=io.BytesIO(harness), mode="r:gz") as tgz:
    hook = tgz.extractfile("./tools/wkharness-lite.sh").read()
    companion = tgz.extractfile("./tools/wkharness-lite-gate.sh").read()
if hashlib.sha256(hook).hexdigest() != HOOK_SHA256:
    raise SystemExit("wkappbot-code hook integrity check failed")
if hashlib.sha256(companion).hexdigest() != COMPANION_SHA256:
    raise SystemExit("wkappbot-code hook companion integrity check failed")
target = pathlib.Path(sys.argv[1])
target.mkdir(parents=True, exist_ok=True)
(target / "wkharness-lite.sh").write_bytes(hook)
(target / "wkharness-lite-gate.sh").write_bytes(companion)
print("PASS: pinned wkappbot-code 1.2.10 shell guard integrity")
