"""Extract only the release-pinned preflight hook; never install npm packages or run installers."""
import hashlib
import io
import pathlib
import sys
import tarfile
import urllib.request

# 1.2.9: the gate must refuse `git checkout -- .` (rc 2). The Android family hook
# (wk-family-hook.sh, step 1b) runs that command as its gate self-check and refuses
# every agy/codex tool call when the gate allows it; the 1.0.19 gate returned rc 0.
URL = "https://registry.npmjs.org/wkappbot-code/-/wkappbot-code-1.2.9.tgz"
PACKAGE_SHA512 = "7f57241223cfb9cabd05408b4d146374bd4fdd39bd8fca1311cc09cb529cfff3237e79d99e8483e72fa0c04016249ebf6210ca2e5691169328132ad1ac2eb6b6"
HOOK_SHA256 = "c343a1f6bffcec38890434f462a8fef51549432923ff0c14b270b05c7cc2cf30"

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
print("PASS: pinned wkappbot-code 1.2.9 shell guard integrity")
