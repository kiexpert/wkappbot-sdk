#!/usr/bin/env bash
# CI-only public test. No APK installation, signing, release, phone or microphone.
set -euo pipefail
if [[ $# = 0 || ${1:-} = --help || ${1:-} = -h ]]; then
  echo 'Usage (GitHub-hosted isolated Linux CI only): ci-emulator.sh --prepare|--smoke'
  exit 0
fi
[[ $# = 1 && ( $1 = --prepare || $1 = --smoke ) ]] || exit 2
[[ ${GITHUB_ACTIONS:-} = true && ${RUNNER_OS:-} = Linux && ${RUNNER_ENVIRONMENT:-} = github-hosted ]] || {
  echo 'Refusing outside a disposable GitHub-hosted Linux runner' >&2; exit 2;
}
: "${RUNNER_TEMP:?}"
[[ -d "$RUNNER_TEMP" ]]
work="$(realpath "$RUNNER_TEMP")/wk-diar-native-smoke"
here=$(cd "$(dirname "$0")" && pwd)
source_sha=abb0523d8c9cd47737ebf0f6cbe389e5537ff0f8
llama_sha=bd4f514db14d87fded667787a7a963bfbaa98e89
spm_sha=31646a467d2051eb904e0b45de3a73e91fe1c1e3
model_rev=f667ed73aee57d40cc39428eb768b4fd87a0a29e
model_sha=08456d9e22cd9a323c0364d98375f3746d6e68507ebb705cd46438c534c7a3a1
wav_sha=f00f92e53115a4a6724aec0ddaf9c675df6d5fabd3a489b43fffe56ba52a3ae9
fixture="$work/nemo/test_files/diar/ami_en2002d_2132.wav"
model="$work/model.gguf"
fetch() {
  # TLS-only, bounded transfer. Content hash is mandatory before use.
  curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
    --retry 2 --connect-timeout 20 --max-time 360 --max-filesize "$2" -o "$3" "$1"
}
sha256() {
  printf '%s  %s\n' "$1" "$2" | sha256sum --check --status
}
if [[ $1 = --prepare ]]; then
  [[ ! -e "$work" && ! -L "$work" ]] || { echo 'Require fresh runner scratch' >&2; exit 2; }
  mkdir "$work"
  export GIT_TERMINAL_PROMPT=0 GIT_LFS_SKIP_SMUDGE=0
  git clone --depth 1 --branch v0.3.1 https://github.com/NVIDIA/NeMo-Speech.cpp.git "$work/nemo"
  [[ $(git -C "$work/nemo" rev-parse HEAD) = "$source_sha" ]]
  git -C "$work/nemo" -c protocol.file.allow=never submodule update --init --depth 1 -- llama.cpp
  [[ $(git -C "$work/nemo/llama.cpp" rev-parse HEAD) = "$llama_sha" ]]
  git -C "$work/nemo" apply --check "$here/android-port.patch"
  git -C "$work/nemo" apply "$here/android-port.patch"
  sha256 "$wav_sha" "$fixture"

  fetch "https://codeload.github.com/google/sentencepiece/tar.gz/$spm_sha" 20000000 "$work/spm.tar.gz"
  sha256 b4eb17e6bea5c9380ddd79d04d01d6aa5e280be8f3e3cef1f745a80e6d9451ce "$work/spm.tar.gz"
  mkdir "$work/spm"
  tar -xzf "$work/spm.tar.gz" --strip-components=1 -C "$work/spm"
  fetch https://dl.google.com/android/repository/android-ndk-r27d-linux.zip 663956036 "$work/ndk.zip"
  [[ $(stat -c %s "$work/ndk.zip") = 663956036 ]]
  printf '%s  %s\n' 22105e410cf29afcf163760cc95522b9fb981121 "$work/ndk.zip" | sha1sum --check --status
  unzip -q "$work/ndk.zip" -d "$work"
  rm "$work/ndk.zip"
  export ANDROID_NDK_HOME="$work/android-ndk-r27d"
  fetch "https://huggingface.co/nvidia/Nemotron-3-Diarization/resolve/$model_rev/Nemotron-3-Diarization.q8_0.gguf" 107012128 "$model"
  [[ $(stat -c %s "$model") = 107012128 ]]
  sha256 "$model_sha" "$model"

  python3 -m venv "$work/tools"
  "$work/tools/bin/python" -m pip --disable-pip-version-check install --only-binary=:all: --no-deps cmake==3.31.6 ninja==1.11.1.3
  export CMAKE_BIN="$work/tools/bin/cmake" NINJA_BIN="$work/tools/bin/ninja" JOBS=4
  "$CMAKE_BIN" --version
  "$NINJA_BIN" --version
  readelf="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
  for abi in arm64-v8a x86_64; do
    bash "$here/build-smoke-android.sh" "$abi" "$work/nemo" "$work/spm" "$work/$abi"
    for file in "$work/$abi/device/"*.so "$work/$abi/device/diar-smoke"; do
      "$readelf" -lW "$file" | awk '$1=="LOAD"{n++;if($NF!="0x4000")bad=1} END{exit (!n||bad)}'
      if [[ $abi = arm64-v8a ]]; then "$readelf" -h "$file" | grep -E 'Machine:.*AArch64'; else "$readelf" -h "$file" | grep -E 'Machine:.*(X86-64|x86-64)'; fi
    done
    echo "NATIVE_LINK_PASS abi=$abi platform=android-29"
  done
else
  [[ -d "$work/x86_64/device" && ! -L "$work" ]]
  sha256 "$model_sha" "$model"; sha256 "$wav_sha" "$fixture"
  export WK_ANDROID_CI_EMULATOR=1 ADB_SERIAL=emulator-5554
  bash "$here/run-emulator-smoke.sh" x86_64 "$work/x86_64/device" "$model" "$fixture" | tee "$work/smoke.log"
  [[ $(grep -c '^DIAR_SMOKE_PASS ' "$work/smoke.log") = 1 ]]
  echo 'ANDROID_EMULATOR_NATIVE_PASS abi=x86_64 api=34 (functional, not timing/physical phone)'
fi
