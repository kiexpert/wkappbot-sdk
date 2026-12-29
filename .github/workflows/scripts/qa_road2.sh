#!/usr/bin/env bash
# Road 2 of qa-triage: a small Qwen model under llama.cpp on this runner, only for this repository's own checks.
#   qa_road2.sh         self-test (no network): a wrong pin is not accepted
#   qa_road2.sh DIR     fetch into DIR what is not there yet, check both pins, serve on 127.0.0.1:8871
# llama.cpp is MIT, Qwen3-4B is Apache-2.0.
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
server_zip="llama-b6500-bin-ubuntu-x64.zip"
server_sha=716803084e565fe779bc2d01ea576c418be141f8fabac97509bc6d7c3cd786b2
model="Qwen3-4B-Q4_K_M.gguf"
model_sha=7485fe6f11af29433bc51cab58009521f205840f5b4ae3a32fa7f92e8534fdf5
fetch() { # file sha url
  pinned "$dir/$1" "$2" && return 0
  curl -fsSL --retry 2 -o "$dir/$1" "$3"
  echo "$2  $dir/$1" | sha256sum -c --quiet
}
fetch "$server_zip" "$server_sha" "https://github.com/ggml-org/llama.cpp/releases/download/b6500/$server_zip"
fetch "$model" "$model_sha" "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/bc640142c66e1fdd12af0bd68f40445458f3869b/$model"
unzip -oq "$dir/$server_zip" -d "$dir/llama"
LD_LIBRARY_PATH="$dir/llama/build/bin" nohup "$dir/llama/build/bin/llama-server" -m "$dir/$model" -c 8192 \
  -t "$(nproc)" --host 127.0.0.1 --port 8871 --jinja > "$dir/server.log" 2>&1 &
for _ in $(seq 120); do
  curl -sf http://127.0.0.1:8871/health >/dev/null && exit 0
  sleep 2
done
echo "road 2: server not ready"; tail -5 "$dir/server.log"; exit 1
