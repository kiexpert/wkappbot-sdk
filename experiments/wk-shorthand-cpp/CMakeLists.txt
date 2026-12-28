cmake_minimum_required(VERSION 3.16)
project(wk_shorthand_cpp CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

find_package(Threads REQUIRED)

# Thin C ABI library: link this from C# P/Invoke (desktop) or Android NDK JNI.
add_library(wk_shorthand STATIC wk_shorthand_capi.cpp)
target_include_directories(wk_shorthand PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(wk_shorthand PRIVATE -O3 -ffp-contract=off)
target_link_libraries(wk_shorthand PUBLIC Threads::Threads)

# Bench + parity + stress + multi-track driver.
add_executable(wk_shorthand_bench bench.cpp)
target_compile_options(wk_shorthand_bench PRIVATE -O3 -ffp-contract=off)
target_link_libraries(wk_shorthand_bench PRIVATE wk_shorthand Threads::Threads)
