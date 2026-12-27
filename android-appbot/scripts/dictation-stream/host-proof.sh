#!/usr/bin/env bash
# Builds app/src/main/cpp/dictation-stream/bridge.cpp for this Linux host and runs HostProof on the model's own Korean test wavs.
# Usage: host-proof.sh WORKDIR (no argument: offline self-check). Needs g++, a JDK, curl, unzip. Downloads about 150 MB, every file digest-checked.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/fetch.sh"
if [ $# -eq 0 ]; then pins_ok; echo "self-check ok: usage: host-proof.sh WORKDIR"; exit 0; fi
W="$1"; mkdir -p "$W/model" "$W/classes"
M=https://huggingface.co/k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16/resolve/84fd200583460a3adb7f68b8dd6a740359a775ff
get() { [ -f "$W/model/$(basename "$1")" ] && echo "$2  $W/model/$(basename "$1")" | sha256sum -c - >/dev/null 2>&1 || fetch "$M/$1" "$2" "$W/model/$(basename "$1")"; }
get encoder-epoch-99-avg-1.int8.onnx 8d0b1aa24fbedd4e3948564ab7facd151b8ce9b0c48fc987c541de2de3af5697
get decoder-epoch-99-avg-1.int8.onnx 68ea197936aabd249f38b53a87c775422bca64428ad4427d0e6e8092593e71fb
get joiner-epoch-99-avg-1.int8.onnx 128b80a66a1f718488af8560f9d15895109b99ff3e573f0a0130e03774ef1ced
get tokens.txt 016bdf0965029263b7ad01b742366ee542ef0bef38261510e8176ff6f2e9e668
get test_wavs/0.wav 0faf0b037efe428e5e561195f4d2aa148b2a0a2a5fc540b2c184b9d5c241e984
get test_wavs/1.wav b59bf1209d0d37088335d94f21394f31d794743bc9c849e3a4c9932a985c0bae
get test_wavs/2.wav ed95184720061842e8f0f5df7e5826f97b0b26cd3c9bff18709f5be07ff18728
get test_wavs/3.wav b1d2de5f90c73dfacddc1d6ab93a41427c89573f261ed2d425a6a37b3ee32931
fetch "$CORE_WHEEL_URL" "$CORE_WHEEL_SHA" "$W/core.whl"
unzip -qo "$W/core.whl" 'sherpa_onnx/include/*' 'sherpa_onnx/lib/*' -d "$W/wheel"
JAVA_HOME="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
g++ -std=c++17 -shared -fPIC -O2 -I "$JAVA_HOME/include" -I "$JAVA_HOME/include/linux" -I "$W/wheel/sherpa_onnx/include" \
  "$HERE"/../../app/src/main/cpp/dictation-stream/{bridge,speaker}.cpp -L "$W/wheel/sherpa_onnx/lib" -lsherpa-onnx-c-api \
  -Wl,-rpath,"$W/wheel/sherpa_onnx/lib" -o "$W/libwk_dictation_stream.so"
javac -encoding UTF-8 -d "$W/classes" "$HERE/../../app/src/main/java/kr/kivilab/appbot/ui/DictationStreamNative.java" "$HERE/HostProof.java"
cat > "$W/Main.java" <<'JAVA'
public final class Main {
    public static void main(String[] a) throws Exception {
        System.load(a[0]);
        var c = Class.forName("kr.kivilab.appbot.ui.HostProof").getMethod("main", String[].class);
        c.invoke(null, (Object) java.util.Arrays.copyOfRange(a, 1, a.length));
    }
}
JAVA
javac -d "$W/classes" "$W/Main.java"
echo "host: $(nproc) CPUs, $(uname -m); numbers below are measured on this host, not on a phone"
java -Dstdout.encoding=UTF-8 -cp "$W/classes" Main "$W/libwk_dictation_stream.so" "$W/model" "$W"/model/{0,1,2,3}.wav
