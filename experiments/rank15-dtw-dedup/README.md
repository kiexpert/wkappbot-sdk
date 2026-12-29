# Opt-in exact sampled24 vector index and bounded query cache

No automatic loading, no default integration, no database writes or observation deletion. Explicitly wrap a compatible exact DTW24 scorer (such as NativeBatch) in VectorIndex. The complete ordered set of original logical rows remains indexed; identical 48-byte sampled vectors share a calculation only. Byte equality, not a hash-only key, is used. An inverse map scatters exact int32 scores back to original row order, including every tied score and differing observation identity. Rebuild the index when references or scorer semantics change. Caller reference arrays may change after construction without changing the snapshot; no mutable source array retained. Use the existing scorer ordinarily for one-off, small or unique-heavy banks.

    index = VectorIndex(native_scorer, sampled24_u16_refs)
    exact_scores = index.dtw24_batch(sampled24_u16_query)

Optional query_cache_bytes (default zero, hard max 64 MiB) enables LRU per snapshot keyed by the entire exact 48-byte query, with Python byte equality after dictionary lookup. Cached distances use a private copy and scatter returns a fresh output. Approximate accounted bytes include payload, key and 256 bytes per entry; not a guarantee of process RSS. Cache only valid for this fixed reference index and unchanged scorer; construct a new index for new references, and clear_cache() to release cached query entries. No disk persistence.

Independent numeric diagnostic: 96,206 valid rows contained 91,039 distinct sampled24 vectors (5.37% duplicates), processing 16 queries with exact native baseline 616.09ms versus index 586.28ms (1.051x), setup 38.12ms (break-even approximately 21 same-bank queries). Index arrays occupy 5,139,520 bytes, setup traced peak 16,741,079 bytes; original source arrays remain separate if caller retains them. Small 32/64 and all-stratum 12,216 reference panels had almost no duplicates and were slower. Repeating the identical 16 query vectors with 8 MiB cache warmed 620.29ms→6.20ms; intentionally repeated workload, real recurrence unknown. Not a target-device or production throughput claim. No representative pruning.

Test:
    python test_vector_index.py SCORER_MODULE_DIR SCORER_LIBRARY CORE_DIR

Tests use generated valid 15-bit vectors only, including all duplicates, no duplicates, ties, reference mutation, output mutation, exact query changes, LRU and input rejection. Native scorer and core are existing dependencies, not copied or changed.
