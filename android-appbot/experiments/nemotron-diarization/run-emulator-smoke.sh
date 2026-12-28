#!/usr/bin/env bash
# Explicitly opt in to an isolated CI emulator; never auto-select a device.
set -euo pipefail
if [[ $# = 0 || ${1:-} = --help || ${1:-} = -h ]]; then
    echo 'usage: WK_ANDROID_CI_EMULATOR=1 ADB_SERIAL=emulator-N run-emulator-smoke.sh arm64-v8a|x86_64 LIBDIR MODEL WAV'; exit 0
fi
[[ "${WK_ANDROID_CI_EMULATOR:-}" = 1 && "${ADB_SERIAL:-}" =~ ^emulator-[0-9]+$ ]] || { echo 'Refusing: explicit disposable CI emulator serial and opt-in required' >&2; exit 2; }
[[ $# = 4 ]] || { echo 'usage: run-emulator-smoke.sh arm64-v8a|x86_64 LIBDIR MODEL WAV' >&2; exit 2; }
abi=$1;l=$2;model=$3;wav=$4
[[ "$abi" = arm64-v8a || "$abi" = x86_64 ]] || exit 2
[[ $(sha256sum "$model"|cut -d' ' -f1) = 08456d9e22cd9a323c0364d98375f3746d6e68507ebb705cd46438c534c7a3a1 ]]
[[ $(sha256sum "$wav"|cut -d' ' -f1) = f00f92e53115a4a6724aec0ddaf9c675df6d5fabd3a489b43fffe56ba52a3ae9 ]]
command -v adb >/dev/null; command -v readelf >/dev/null; command -v timeout >/dev/null
files=(diar-smoke libc++_shared.so libggml-base.so libggml-cpu.so libggml.so libnemo_speech_asr.so libnemo_speech_asr_c.so)
for file in "${files[@]}"; do
    [[ -f "$l/$file" ]]
    if [[ "$abi" = arm64-v8a ]]; then readelf -h "$l/$file" | grep -q 'Machine:.*AArch64'; else readelf -h "$l/$file" | grep -q 'Machine:.*X86-64'; fi
done
readelf -l "$l/diar-smoke" | grep -q '/system/bin/linker64'
a=(adb -s "$ADB_SERIAL")
[[ $("${a[@]}" shell getprop ro.kernel.qemu | tr -d '\r') = 1 ]]
[[ $("${a[@]}" shell getprop ro.product.cpu.abi | tr -d '\r') = "$abi" ]]
[[ $("${a[@]}" shell getprop sys.boot_completed | tr -d '\r') = 1 ]]
sdk=$("${a[@]}" shell getprop ro.build.version.sdk | tr -d '\r')
[[ "$sdk" =~ ^[0-9]+$ ]] && (( sdk >= 29 ))
# mktemp returns a dedicated path; cleanup only that exact directory in this emulator.
remote=$("${a[@]}" shell 'mktemp -d /data/local/tmp/wk-diar-smoke.XXXXXX' | tr -d '\r')
[[ "$remote" =~ ^/data/local/tmp/wk-diar-smoke\.[A-Za-z0-9]+$ ]]
trap '"${a[@]}" shell rm -rf -- "$remote"' EXIT
for file in "${files[@]}"; do "${a[@]}" push "$l/$file" "$remote/$file"; done
"${a[@]}" push "$model" "$remote/model.gguf"
"${a[@]}" push "$wav" "$remote/fixture.wav"
"${a[@]}" shell chmod 700 "$remote/diar-smoke"
timeout 600 "${a[@]}" shell "LD_LIBRARY_PATH=$remote $remote/diar-smoke $remote/model.gguf $remote/fixture.wav"
