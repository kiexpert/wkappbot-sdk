# CC0 Korean pronunciation v3 — two-file bounded resume delta
Original v3 metadata and source record/speaker proofs are exact byte-identical;
old v3 partial receipt SHA61e51bbbd50c991f33b42c111787ace794b585a188738bfe1ccdc0195ac45ff2
completed ten of twelve source files then HTTP429 Retry-After600. After the
cooldown elapsed, exactly the two previously uncollected original WAV URLs
were requested once, serially, no other files, no alternate endpoint, no errors.
Actual sources 끓다 (M149544473), 나비 (M149537830), sum1.968 seconds.
CC0 https://creativecommons.org/publicdomain/zero/1.0/, attribution
Lingua Libre / Wikimedia Commons / 호로조, existing same public speaker group
Q1357738 (not independent new speaker). Exact P9533 labels are source hints
only, not independently adjudicated truth. Ordinary human pronunciation, no whisper/TTS.
Original file byte size and SHA1 verified, raw/PCM SHA256s preserved;
1,1.5,2,3x nominal dependent variants, 3x chained atempo. Eight valid
distinct sequences, 348 Rank15 positions, known source/PCM/frame overlap0
against exact review base118570. No raw audio or decoded PCM retained.
No confirmed hits, no verified lexical label, no automatic accept, no
training/standard/canonical/lexical join, no production activation.

Explicit acquisition command only in isolated scratch directory after provider
cooldown and authorized use, with original receipt and exact review base:
    python acquire_delta.py --run --base BASE.sqlite --old-receipt OLD-candidates.json
No-argument prints usage; one bounded attempt only, existing receipt fails closed.
Do not run in immutable published receipt directory (fresh acquisition evidence
must never overwrite published receipt). No need to reacquire for tests.

Copy-only same metadata-v2 contract importer:
    python import_ko_isolated_metadata_v3_delta.py --base BASE.sqlite --base-sha256 VERIFIED_SHA --output-copy NEW.sqlite --receipt-directory korean-lingua-coda-v3-delta
    python test_ko_isolated_metadata_v3_delta.py
Optional exact full-base test KO_META_V3_DELTA_BASE points to 118570 copy SHA
a1e2ca7ee4671cf46e93042c6112b947f71dee124cd2ee0c2367753afe3a2f73.
Actual full review copy 118578 SHA5bbc6e1fee57955978e0a452ba036f8032645bc0969e57320135ac92ce368e32;
replay0, original tuples/meta/DDL unchanged, integrity/FK pass.
Source-only artifact, not a new table or DB deployment.
