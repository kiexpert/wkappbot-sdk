cmake_minimum_required(VERSION 3.22)
project(wk_git_bionic_proof LANGUAGES C)
include(FetchContent)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(BUILD_CLI OFF CACHE BOOL "" FORCE)
set(BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(USE_SSH OFF CACHE STRING "" FORCE)
set(USE_HTTPS OFF CACHE STRING "" FORCE)
set(USE_SHA256 Builtin CACHE STRING "" FORCE)
set(USE_NTLMCLIENT OFF CACHE BOOL "" FORCE)
set(USE_GSSAPI OFF CACHE BOOL "" FORCE)
set(USE_ICONV OFF CACHE BOOL "" FORCE)
set(USE_BUNDLED_ZLIB ON CACHE BOOL "" FORCE)
# libgit2 v1.9.7 includes upstream's Android-without-HOME fix.
FetchContent_Declare(libgit2
    URL https://codeload.github.com/libgit2/libgit2/tar.gz/49e408b3208bc3093757a1c2db938d3590f3f412
    URL_HASH SHA256=173c45822177d73bb1a97555d864ad04a3e0486eb0bc3455443a4669a35d8aa2
    DOWNLOAD_EXTRACT_TIMESTAMP FALSE)
FetchContent_MakeAvailable(libgit2)
add_executable(wk_git_proof proof.c)
target_include_directories(wk_git_proof SYSTEM PRIVATE "${libgit2_SOURCE_DIR}/include")
target_link_libraries(wk_git_proof PRIVATE libgit2package)
target_compile_features(wk_git_proof PRIVATE c_std_99)
target_compile_options(wk_git_proof PRIVATE -Wall -Wextra -Werror)
