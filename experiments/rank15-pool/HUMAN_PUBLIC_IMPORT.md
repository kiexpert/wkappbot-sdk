# Reproducible copy-only human candidate import

This script uses reviewed candidate contract in PR #1641 and public noncanonical candidate manifests in PR #1629. It does not publish or alter the current production pool. Supply an exact, read-only downloaded base and a new destination; existing destinations are refused. Example from experiments/rank15-pool:

```sh
python import_public_candidates.py \
 --base /path/to/main_pool.sqlite \
 --base-sha256 f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc \
 --output-copy /path/to/review-copy.sqlite \
 --manifest ../human-rank15-candidates/20261230/manifest.json 58d7174b56c295c8839047f6c6e558263066a1a796c80f391cf4c5fe85736f6b \
 --manifest ../human-rank15-candidates/20261230/delta-10/manifest.json b2ad43560cb5ee75533599c6e09e4dd253b65bf5848a1b0da121fc84910b29cf
```

Output is JSON with exact import, duplicate and preserved-row counts. Manifest paths and hashes are explicit; source and packed code SHA, stable candidate ID, license group and unconfirmed role validated. Opaque row keys are stable independent of order (origin_row = first 60 bits of candidate SHA; collision fails closed). Exact known PCM duplicates are skipped; frame equality alone does not collapse observations. Missing base PCM digests cannot be checked against waveform identity.

2026-12-30 exact public snapshot: 114575 -> 116903; 2328 actual candidate rows from 97 provenance references, zero known exact PCM aliases, repeat inserts 0, all original rows and metadata equal, integrity/FK pass. 1346 unaligned, 730 chart-position-derived, 252 explicit source transcriptions; none are separate human-audited acoustic gold. Label hint classes are stored separately from canonical/lexical identity and recognition hits; all new rows remain lexical_join_eligible=false and no auto acceptance. Variants of one utterance are not independent recordings.

## Technical YouTube evidence
Source captions, subtitles and filenames are not phonetic alignment. For verified lexical enrollment, independently review actual licensed source audio and precise word/phonetic span against a transcript, preserve source hash, timestamps and reviewer provenance, and verify the target lexeme; never derive verified hits from an annotation alone. Do not splice a caption string onto all window codes. A new verified enrollment protocol and actual consumer review are required separately, including independent source-held recognition and unknown/noise control. No claim of 100% or actual deployed improvement follows from candidate import.

Public candidate-only data keeps source-license terms (including share-alike); no private device or raw audio is included. Don't distribute this experimental copy until unknown-lane semantics and all consumers are approved. This does not create another canonical database.
