#!/usr/bin/env bash
# Ubuntu-only execution (x86-64 and ARM64); generic Windows self-tests retain syntax checks.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
: "${BASE_SHA:?set comparison base SHA from the GitHub event}"
roots=(rank15-representative-opt rank15-dtw-native rank15-dtw-bounds rank15-dtw-simd rank15-dtw-dedup rank15-dtw-neon rank15-compact-adapter)
paths=()
for root in "${roots[@]}"; do paths+=("experiments/$root"); done
# GitHub's first push has an all-zero before SHA. Compare that branch
# with its verified main merge base; never turn an invalid base into a skip.
if [[ ! "$BASE_SHA" =~ ^[[:xdigit:]]{40}$ ]]; then
  echo "Invalid Rank15 comparison SHA" >&2
  exit 1
fi
if [[ "$BASE_SHA" == 0000000000000000000000000000000000000000 ]]; then
  base="$(git merge-base HEAD refs/remotes/origin/main)" || {
    echo "Cannot determine Rank15 comparison base for first push" >&2
    exit 1
  }
else
  base="$(git rev-parse --verify --end-of-options "$BASE_SHA^{commit}")" || exit 1
fi
echo "Rank15 comparison base: $base"
# Check exact Git pathspecs (not substring matches). Missing unchanged future
# roots are expected before integration; deleted roots fail before any test.
present=0
for dir in "${paths[@]}"; do
  if [[ -d "$dir" ]]; then
    present=1
  elif git diff --quiet "$base" HEAD -- "$dir/"; then
    echo "Not yet present (unchanged): $dir"
  else
    rc=$?
    if (( rc != 1 )); then exit "$rc"; fi
    echo "Changed Rank15 experiment is missing: $dir" >&2
    exit 1
  fi
done
if (( ! present )); then
  echo "No Rank15 experiment suites present on this revision"
  exit 0
fi
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
python3 -m venv "$tmp/venv"
"$tmp/venv/bin/pip" install --disable-pip-version-check numpy==2.2.6
py="$tmp/venv/bin/python"
core="$PWD/experiments/rank15-expansion"
rep="$PWD/experiments/rank15-representative-opt"
native="$PWD/experiments/rank15-dtw-native"
bound="$PWD/experiments/rank15-dtw-bounds"
simd="$PWD/experiments/rank15-dtw-simd"
dedup="$PWD/experiments/rank15-dtw-dedup"
neon="$PWD/experiments/rank15-dtw-neon"
flags=(-std=c++20 -O3 -fPIC -shared -Wall -Wextra -Werror)
if [[ -d "$rep" ]]; then
  "$py" "$rep/test_optimizer.py" "$core/rank15_core.py"
fi
if [[ -d "$PWD/experiments/rank15-compact-adapter" ]]; then
  "$py" "$PWD/experiments/rank15-compact-adapter/test_compact.py" "$core/rank15_core.py"
fi
if [[ -d "$native" || -d "$bound" || -d "$simd" || -d "$dedup" || -d "$neon" ]]; then
  g++ "${flags[@]}" "$native/dtw24_native.cpp" -o "$tmp/libdtw24.so"
fi
if [[ -d "$native" ]]; then
  "$py" "$native/test_native.py" --core "$core/rank15_core.py" --library "$tmp/libdtw24.so"
fi
if [[ -d "$bound" ]]; then
  g++ "${flags[@]}" "$bound/dtw24_bound_native.cpp" -o "$tmp/libbound.so"
  "$py" "$bound/test_bound_search.py" "$tmp/libbound.so" "$native" "$tmp/libdtw24.so" "$core"
fi
if [[ -d "$simd" ]]; then
  # Do not enable AVX globally; generic dispatch and fallback must be portable.
  g++ "${flags[@]}" "$simd/dtw24_simd.cpp" "$native/dtw24_native.cpp" -o "$tmp/libsimd.so"
  g++ "${flags[@]}" -DWK_FORCE_NO_AVX2 "$simd/dtw24_simd.cpp" "$native/dtw24_native.cpp" -o "$tmp/libscalar.so"
  "$py" "$simd/test_simd.py" --core "$core/rank15_core.py" --baseline "$tmp/libdtw24.so" --library "$tmp/libsimd.so"
  "$py" "$simd/test_simd.py" --core "$core/rank15_core.py" --baseline "$tmp/libdtw24.so" --library "$tmp/libscalar.so" --expect-disabled
fi
if [[ -d "$dedup" ]]; then
  "$py" "$dedup/test_vector_index.py" "$native" "$tmp/libdtw24.so" "$core"
fi
if [[ -d "$neon" ]]; then
  "$py" "$neon/make_synthetic_fixture.py" "$core" "$tmp/neon-fixture.bin"
  g++ -std=c++20 -O3 -Wall -Wextra -Werror "$native/dtw24_native.cpp" "$neon/dtw24_neon.cpp" "$neon/test_neon.cpp" -o "$tmp/test-neon"
  "$tmp/test-neon" < "$tmp/neon-fixture.bin" | tee "$tmp/neon.txt"
  # On ARM64 the NEON path itself must run; elsewhere only its scalar fallback can.
  if [[ "$(uname -m)" == aarch64 ]]; then
    grep -q 'NEON=1' "$tmp/neon.txt" || { echo "NEON path did not run on ARM64" >&2; exit 1; }
  fi
fi
