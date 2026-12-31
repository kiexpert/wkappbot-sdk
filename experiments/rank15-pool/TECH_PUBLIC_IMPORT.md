# English technical public candidate import (copy-only)

Extends the existing human candidate import with a separate explicit en-us candidate origin, using the same tokens table and SHA key; no change to Korean or classified legacy semantics. Input receipts are already public on research branch #1641 head 08782ee2ac57da7e7b374a74ce8e39332c32c4a1:

- human-tech-vocab-growth-20261230/candidates.json: SHA256 bfba099b25512a1630b031f7ff496e4e5f8a1f10118330bf6d10f8a1435cbbd1; 124 audio-derived word candidate intervals, 372 distinct-PCM rate observations, 31 terms, two conference sources. CC BY 4.0; caption/interpreter agreement is not independently verified gold.
- human-tech-diverse-v2-20261230/aligned-hints.json: SHA256 544e314303b736656f3ff7aa75a1aa13dfec330aa0521020fcc415d21fe015f7; 83 intervals and 249 observations. Preserve both current and prior source split: 18 TEST, 57 exposed TEST→TRAIN stay historical held; 174 other advisory TRAIN. All archive-only and training_eligible=false.
- Use prior Korean manifest command in HUMAN_PUBLIC_IMPORT.md, adding these two explicit arguments (each on the same command):
  --technical-receipt human-tech-diverse-v2-20261230/aligned-hints.json 544e314303b736656f3ff7aa75a1aa13dfec330aa0521020fcc415d21fe015f7
  --technical-receipt human-tech-vocab-growth-20261230/candidates.json bfba099b25512a1630b031f7ff496e4e5f8a1f10118330bf6d10f8a1435cbbd1

Use a new output filename. All opaque English rows have null canonical/codepoint, explicit unknown noise, training_eligible=false, no automatic acceptance, no lexical joins, zero verified-hit increments. Source interval, caption agreement, receipt/model/source/PCM and code hashes and source attribution remain in extra. The candidate identity binds source interval, term hint, rate, PCM/rank hashes, current/previous source split and receipt SHA; crossing source/PCM roles is refused. Technical spelling is never used as active label.

Measured 114575 official base +2328 Korean +621 English =117524 rows. No known PCM duplicate or frame hash overlap, replay zero. Prior 116903 official+Korean rows are tuple-for-tuple equal, metadata untouched, integrity and FK checks pass. 546 advisory source hints and 75 historical-held archive-only English rows, 38 unique hints, zero verified lexical/hits. All source terms and timestamps are unverified interpreter+caption hints, not recognition accuracy.

Self-contained tests: python test_technical_hint_rows.py; optional exact copies: RANK15_TEST_KOREAN_COPY and RANK15_TEST_TECH_COPY. Existing contract/importer tests pass. No release, device test, raw upload, or verified recognition improvement. Keep this copy review-only pending actual consumer approval and independently adjudicated labels.
