#!/usr/bin/env bash
set -euo pipefail
if (( $# == 0 )); then
  echo 'Usage: check-direct-apk.sh APK SDK_BUILD_TOOLS BASELINE_SHA256,DOTPROD_SHA256 [--signed]'
  exit 0
fi
[[ "$#" == 3 || ( "$#" == 4 && "${4:-}" == --signed ) ]]
[[ "$3" =~ ^[a-f0-9]{64},[a-f0-9]{64}$ ]]
apk="$1"; tools="$2"; native_sha="${3%,*}"; dotprod_sha="${3#*,}"
if [[ "${4:-}" == --signed ]]; then "$tools/apksigner" verify --print-certs "$apk"; fi
"$tools/aapt" dump badging "$apk" | grep -E "package: name='kr\.kivilab\.appbot'"
manifest=$("$tools/aapt" dump xmltree "$apk" AndroidManifest.xml)
grep -q 'android.permission.RECORD_AUDIO' <<< "$manifest"
grep -q 'android.permission.FOREGROUND_SERVICE_MICROPHONE' <<< "$manifest"
python3 - "$manifest" <<'PY'
import re,sys
src=sys.argv[1]
for node in re.split(r'(?m)^\s*E: service ',src)[1:]:
    node=re.split(r'(?m)^\s*E: (?:receiver|activity|service|provider) ',node,maxsplit=1)[0]
    if not re.search(r'android:name[^\n]*\.McpServer"',node): continue
    assert re.search(r'android:exported[^\n]*0x0\s*$',node,re.M), 'MCP service not private'
    val=re.search(r'android:foregroundServiceType[^\n]*\)0x([0-9a-f]+)',node)
    assert val and int(val.group(1),16)==0x40000080,'same service lacks specialUse plus microphone'
    break
else: raise AssertionError('MCP service not in manifest')
PY
actual="$(unzip -p "$apk" lib/arm64-v8a/libwk_dictation_whisper.so | sha256sum | cut -d' ' -f1)"
[[ "$actual" = "$native_sha" ]]
actual="$(unzip -p "$apk" lib/arm64-v8a/libwk_dictation_whisper_dotprod.so | sha256sum | cut -d' ' -f1)"
[[ "$actual" = "$dotprod_sha" ]]
if unzip -Z1 "$apk" | grep -Ei '(^|/)(ggml-(tiny|silero|small-q5_1\.bin$)|[^/]*\.(wav|pcm))'; then
  echo 'Unexpected bundled dictation model or raw audio' >&2
  exit 1
fi
unzip -Z1 "$apk" | grep -Fx 'assets/dictation-notices/whisper.cpp-LICENSE' >/dev/null
echo "PASS: existing direct package, private microphone FGS, exact native library and no bundled dictation audio/model"
sha256sum "$apk"
