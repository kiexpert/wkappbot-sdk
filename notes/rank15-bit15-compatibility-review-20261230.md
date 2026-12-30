# Rank15 bit15 proposal — compatibility audit (review only)

PR #1678 reviewer comment 8217373732 proposes bit15 non_t0_resonance.
The existing 15-bit product contract must not be silently changed.

## Offline evidence

Run `python experiments/rank15-bit15-review-20261230/verify_bit15.py --pool /path/to/main_pool.sqlite`.
This opens the original pool immutable read-only, uses stdlib only and requires an explicit argument. No network, mutations, output file or new database.

Original 114,575 rows: 114,575 raw SHA and 114,575 low15 masked SHA match stored frames_sha256; 4,584,789 words, zero bit15 set, zero odd lengths. Mixed test words change raw SHA; low15 masking restores original SHA; legacy validity gate rejects flagged words. This demonstrates byte compatibility, not onset detector accuracy.

## Current code gates

Repo paths relative to android-appbot/app/src/main/java/**/appbot/ui:
- Rank15LocalCandidateWriter.kt blob a8e62f2ed3e1729ff318c8db4ad98ecc3e5d6b45: offer at lines87 and validCode256–257 reject values >32767 before persistence; append hashes original byte array (raw observation). Replay checks exact bytes and hash.
- Rank15LocalDb.kt blob 332d4e857d6f9b6e8fc28935963ebae2909b5c4b lines34–40 verifies original raw byte SHA and reads unsigned full words. A masked hash paired with flagged raw bytes fails hash check; a matching raw hash can pass this read gate but public Rank15PolicySearch scoring rejects the flagged sequence, and Rank15LocalJoin falls back per signed policy.
- Rank15CandidateSearch.kt blob 2ae717257da8a9d0f1c5271bd536f206139f1612 lines21,55,63–64 rejects flagged query or reference. Rank15PolicySearch.kt blob 6a074535906c84b075b956a62c8c6d74e2982aee lines74,149,197,244–245 similarly rejects.
- Rank15ObservationArchive.kt blob db4874b202c850732a273704692aa73d5a004b68 lines35,50–51,59,74 rejects flagged review keys or archive words, checks raw whole WK15OBS1 asset SHA.
- Rank15PublicCandidateBundle.kt blob 506d8b261dbe8ec23b43685e4e87828aa6e7e6a4 lines75–88 checks exact whole signed review asset SHA; lines130,134 pass unsigned u16 frames into strict Rank15CandidateSearch.build. A reauthenticated flagged WK15CAN2 asset still fails parse/build.
- Rank15EnginePolicy.kt blob d59d671192fd9383382b55e943b34cb850897126 line250 validates exact signed asset raw digest.

## Proposed staged contract

1. Legacy rows have no onset class: zero high bit means UNKNOWN unless a versioned producer has actually classified the frame. In a future explicitly versioned encoding, bit0=t0 and bit1=non-t0 only when classified; unavailable classification remains unknown via validity/provenance, not guessed as t0.
2. Preserve current raw u16 bytes, raw digest, event receipt and distinct observations. Derive an additional canonical low15 view for existing exact/approximate matching; never reinterpret existing raw SHA or signed manifest hashes. Same canonical sequence may have different flag masks, labels or observations; retain all of them. Do not insert raw high-bit words into the current legacy local writer or signed assets.
3. First implementation is a reversible diagnostic adapter: explicit version + measured flags, validate canonical permutation codes, fail closed for malformed data; compare low15 existing candidate results exactly; report flag metadata only, no automatic selection. New metadata persistence requires reviewed same-table schema/encoding migration and separate raw/canonical integrity identity, NOT a new physical DB or error table.
4. Candidate t0/non-t0 weighting is a separate experiment; retain non-t0 and unknown candidates, preserve distance-primary and existing signed-policy constraints. Require independent actual speech/echo labels and false onset metrics before weight activation. No claimed lexical gain or verified correction.
