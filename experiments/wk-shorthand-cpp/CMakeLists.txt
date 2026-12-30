cmake_minimum_required(VERSION 3.16)
project(wk_shorthand_cpp CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

find_package(Threads REQUIRED)

# Thin C ABI library: link this from C# P/Invoke (desktop) or Android NDK JNI.
add_library(wk_shorthand STATIC wk_shorthand_capi.cpp wk_shorthand_pipe.cpp)
target_include_directories(wk_shorthand PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(wk_shorthand PRIVATE -O3 -ffp-contract=off)
target_link_libraries(wk_shorthand PUBLIC Threads::Threads)

# Bench + parity + stress + multi-track driver.
add_executable(wk_shorthand_bench bench.cpp)
target_compile_options(wk_shorthand_bench PRIVATE -O3 -ffp-contract=off)
target_link_libraries(wk_shorthand_bench PRIVATE wk_shorthand Threads::Threads)

# Raw PCM -> NDJSON pipe driver (schema v1).
add_executable(wk_pipe_dump tools/pipe_dump.cpp)
target_compile_options(wk_pipe_dump PRIVATE -O3 -ffp-contract=off)
target_link_libraries(wk_pipe_dump PRIVATE wk_shorthand Threads::Threads)

# wkhush CLI: thin wrapper over the C ABI + NDJSON pipe
# (--shorthand --jsonl --fingerprints --speak). Same source builds on
# Linux/macOS/Windows and with the Android NDK toolchain.
add_executable(wkhush tools/wkhush_cli.cpp)
target_include_directories(wkhush PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(wkhush PRIVATE -O3 -ffp-contract=off)
target_link_libraries(wkhush PRIVATE wk_shorthand Threads::Threads)

# C++ contract test of the wkhush CLI pipe path (fingerprints on/off).
add_executable(wk_wkhush_contract_test tests/test_wkhush_contract.cpp)
target_include_directories(wk_wkhush_contract_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(wk_wkhush_contract_test PRIVATE -O3 -ffp-contract=off)
target_link_libraries(wk_wkhush_contract_test PRIVATE wk_shorthand Threads::Threads)

# Self-Echo Suppressor contract test (silent synthetic loopback).
add_executable(wk_self_voice_contract_test tests/test_self_voice_contract.cpp)
target_include_directories(wk_self_voice_contract_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(wk_self_voice_contract_test PRIVATE -O3 -ffp-contract=off)
target_link_libraries(wk_self_voice_contract_test PRIVATE wk_shorthand Threads::Threads)

# Syllable T-zero (phase0) contract test: onset FFT count, mixed guard, alignment, 3,600 s stress.
add_executable(wk_phase0_contract_test tests/test_phase0_contract.cpp)
target_include_directories(wk_phase0_contract_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(wk_phase0_contract_test PRIVATE -O3 -ffp-contract=off)
target_link_libraries(wk_phase0_contract_test PRIVATE wk_shorthand Threads::Threads)

# 1,024-track fan-out saturation contract test (config clamp, no event storage, 0 loop allocs).
add_executable(wk_multi_track_1024_test tests/test_multi_track_1024.cpp)
target_include_directories(wk_multi_track_1024_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(wk_multi_track_1024_test PRIVATE -O3 -ffp-contract=off)
target_link_libraries(wk_multi_track_1024_test PRIVATE Threads::Threads)

# C++ contract test of the pipe (unit mapping + optional --dir <raw folder>).
add_executable(wk_pipe_contract_test tests/test_pipe_contract.cpp)
target_include_directories(wk_pipe_contract_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_link_libraries(wk_pipe_contract_test PRIVATE wk_shorthand Threads::Threads)

# Provisional resonance track contract; original events remain byte-compatible.
add_executable(wk_resonance_candidate_test tests/test_resonance_candidates.cpp)
target_include_directories(wk_resonance_candidate_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(wk_resonance_candidate_test PRIVATE -O3 -ffp-contract=off)
target_link_libraries(wk_resonance_candidate_test PRIVATE wk_shorthand Threads::Threads)

# reset() drops the carried partial hop.
add_executable(wk_reset_carry_test tests/test_reset_carry.cpp)
target_include_directories(wk_reset_carry_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_link_libraries(wk_reset_carry_test PRIVATE Threads::Threads)

# Built-in Korean physical prompt synthesizer contract test (synth_korean.hpp + additive C ABI).
add_executable(wk_synth_korean_contract_test tests/test_synth_korean_contract.cpp)
target_include_directories(wk_synth_korean_contract_test PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(wk_synth_korean_contract_test PRIVATE -O3 -ffp-contract=off)
target_link_libraries(wk_synth_korean_contract_test PRIVATE wk_shorthand Threads::Threads)

if(ANDROID)
  # Android NDK JNI library (real <jni.h> comes from the NDK toolchain).
  # The wkhush target above also builds under the NDK toolchain (arm64-v8a).
  add_library(wk_shorthand_jni SHARED wk_shorthand_jni.cpp wk_resonance_jni.cpp wk_shorthand_capi.cpp wk_shorthand_pipe.cpp)
  target_include_directories(wk_shorthand_jni PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
  target_compile_options(wk_shorthand_jni PRIVATE -O3 -ffp-contract=off)
  target_link_libraries(wk_shorthand_jni PUBLIC Threads::Threads)
else()
  # Host contract test of the JNI bridge against tests/jni_stub/jni.h.
  add_executable(wk_jni_contract_test tests/test_jni_contract.cpp wk_shorthand_jni.cpp)
  target_include_directories(wk_jni_contract_test PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR} ${CMAKE_CURRENT_SOURCE_DIR}/tests ${CMAKE_CURRENT_SOURCE_DIR}/tests/jni_stub)
  target_link_libraries(wk_jni_contract_test PRIVATE wk_shorthand Threads::Threads)
endif()
