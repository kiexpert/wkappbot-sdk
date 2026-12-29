# Optional Rank15 exact nearest-only bounds
Not enabled by default; no new scoring kernel, dictionary, database, or auto-installed library. Requires compatible existing 24-point ±4 weighted Hamming DTW scorer. Use only for a nearest query returning minimum and all tied row indices; not an all-distance API. The full scorer remains default. Set method explicitly to strong or envelope only after target benchmarks. Existing kernel optimal for small pools; experiments suggest only modest benefit for larger groups. No production pool threshold asserted.

Proof: each path pays one cost per row increment and one per column increment, diagonal pays twice. Sum of minimum costs in each allowed row and column is lower bound. First cell forced, override first two minima. Last cell must contribute >=one increment, add end cost−max(last row minimum,last column minimum). A diagonal is valid upper bound. Prune only LB > minimum valid upper bound; equality retained. Envelope variant computes weaker forced-bit costs using AND/OR over the allowed band; no false elimination.

Build on GCC/Clang Linux: 
    c++ -O3 -shared -fPIC dtw24_bound_native.cpp -o libdtw24_bound_native.so
    # optional -march=native only for local benchmark, not portable deployment

Test against existing native scorer module directory and exact rank15_core directory:
    python test_bound_search.py ./libdtw24_bound_native.so SCORER_MODULE_DIR SCORER_LIBRARY CORE_DIR

No source outside this folder modified; call explicitly with a compatible scorer's dtw24_batch implementation. Each search object retains a private snapshot of its validated uint16 input bank; rebuild upon reference changes, and fall back to existing scorer for errors or unsupported platform. Native code assumes validated 15-bit arrays with exactly 24 words per ref; Python wrapper enforces input.
