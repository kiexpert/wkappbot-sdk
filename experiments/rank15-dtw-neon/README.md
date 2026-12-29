# Opt-in ARM64 NEON exact Rank15 DTW24 batch port

Not enabled by default; independent experimental counterpart to the existing scalar exact scorer. No model, DB, representative, or recognition logic changes. No AVX2 duplication. Export wk_dtw24_neon_batch(q, row-major sampled24 refs, count, int32 out) and wk_dtw24_neon_available(). Build and link with existing dtw24_native.cpp. Uses NEON only on AArch64 + ARM_NEON compilation; other platforms and residual 1..7 rows call the existing scalar scorer. Existing validated uint16 15-bit API/inputs unchanged. Scores remain exact using u16 lanes: maximal valid full-path costs <=720, INF30000 plus maximal single transition 30 cannot overflow. vcntq_u8 counts bytes, vpaddlq_u8 sums adjacent byte counts into 8 u16 candidate scores. Original order preserved.

Reproducible test, existing pinned Rank15 core and native source required:
    python make_synthetic_fixture.py CORE_DIR /tmp/rank15-neon-fixture.bin
    c++ -std=c++20 -O3 EXISTING_SCALAR_CPP dtw24_neon.cpp test_neon.cpp -o test-host
    ./test-host </tmp/rank15-neon-fixture.bin
    zig c++ -target aarch64-linux-musl -static -O3 -std=c++20 EXISTING_SCALAR_CPP dtw24_neon.cpp test_neon.cpp -o test-arm
    qemu-aarch64 -cpu max ./test-arm </tmp/rank15-neon-fixture.bin
    qemu-aarch64 -cpu cortex-a76 ./test-arm </tmp/rank15-neon-fixture.bin

Actual isolated verification with official Zig 0.14.1 and QEMU user 10.0.13: ARM Linux musl statically linked AArch64 executable; 456 differential cases/25,679 exact scores including 2,556 synthetic and 23,123 heldout historical-vocal numeric candidate scores. Both CPU models reported NEON=1 and 24,168 SIMD lane rows, 1,511 scalar tail rows, exact parity with pinned Python and existing scalar. Non-ARM fallback also exact. This is emulated ARM64 Linux validation, not Android NDK ABI build, physical Fold5 test or speed claim. No private fixtures or raw audio distributed. Android target integration and actual device benchmark remain separate tasks.
