#!/usr/bin/env bash
# Road 2 of qa-triage: a small Qwen model under llama.cpp on this runner, only for this repository's own checks.
#   qa_road2.sh         self-test (no network): a wrong pin is not accepted
#   qa_road2.sh DIR     fetch into DIR what is not there yet, check both pins, serve on 127.0.0.1:8871
# llama.cpp is MIT, Qwen3-VL-4B is Apache-2.0. Text only: no image part (mmproj) is fetched or loaded.
set -euo pipefail
pinned() { echo "$2  $1" | sha256sum -c --status 2>/dev/null; } # file sha
if [ $# -eq 0 ]; then
  tmp=$(mktemp); trap 'rm -f "$tmp"' EXIT
  printf 'x' > "$tmp"
  pinned "$tmp" "$(sha256sum < "$tmp" | cut -d' ' -f1)" || { echo "FAIL: right pin refused"; exit 1; }
  ! pinned "$tmp" "$(printf '%064d' 0)" || { echo "FAIL: wrong pin accepted"; exit 1; }
  echo "PASS: pin check"
  exit 0
fi
dir="$1"
mkdir -p "$dir/llama"
server_zip="llama-b7100-bin-ubuntu-x64.zip"
server_sha=a34d005333ede5f4f1c327667cce2546ef77ced1263b666199d97896b8e1e09e
model="Qwen3VL-4B-Instruct-Q4_K_M.gguf"
model_sha=66358cb18bb6b3b1b6675aa412c7a88ef01d228f481184d13668e5201c730a0a
fetch() { # file sha url
  pinned "$dir/$1" "$2" && return 0
  curl -fsSL --retry 2 -o "$dir/$1" "$3"
  echo "$2  $dir/$1" | sha256sum -c --quiet
}
fetch "$server_zip" "$server_sha" "https://github.com/ggml-org/llama.cpp/releases/download/b7100/$server_zip"
fetch "$model" "$model_sha" "https://huggingface.co/Qwen/Qwen3-VL-4B-Instruct-GGUF/resolve/1cd86afb9a95c410a6038ab3b40d8b578c892266/$model"
unzip -oq "$dir/$server_zip" -d "$dir/llama"
LD_LIBRARY_PATH="$dir/llama/build/bin" nohup "$dir/llama/build/bin/llama-server" -m "$dir/$model" -c 8192 \
  -t "$(nproc)" --host 127.0.0.1 --port 8871 --jinja > "$dir/server.log" 2>&1 &
for _ in $(seq 120); do
  curl -sf http://127.0.0.1:8871/health >/dev/null && exit 0
  sleep 2
done
echo "road 2: server not ready"; tail -5 "$dir/server.log"; exit 1
