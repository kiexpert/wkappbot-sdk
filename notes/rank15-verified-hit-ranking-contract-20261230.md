# Rank15 verified-hit ranking contract (2026-12-30)

## Owner's intended behavior

Keep competing `(Rank15 sequence, answer)` rows. A new independently verified hit on an existing exact pair increments that pair's verified hit count; a verified different answer for the same sequence is inserted as its own candidate. A replay of the same evidence must not increment again. Unverified capture, interpreter hints, source observations, augmentation and `obs_count` are not verified hits. Preserve their tagged evidence without inventing a hit or deleting alternative answers. Never choose a winner solely from an unverified count.

For future verified ranking, retain acoustic error as the primary sort key; among otherwise equivalent, genuinely backed candidate answers, use verified hits descending, then deterministic answer identity. Preserve tied candidates and uncertainty; no automatic acceptance follows from order. Do not conflate signed policy score parity with the storage key `(token, verified hits DESC, answer)`.

## Exact current source audit

Main `56112f0d16db4f99b8f57ae10aedf8ed5915eeb3`. Kotlin blobs (Git SHA-1, not a content SHA-256):

- `Rank15CandidateSearch.kt` `2ae717257da8a9d0f1c5271bd536f206139f1612`: minimum acoustic distance per label, independent of reference count; sorted distance ascending then canonical syllable ID. Coarse boundary ties included; >40 labels fails closed. Top-five boundary ties retained, `topTied` reflects equal top distances. Identical code assigned to different labels remains separate.
- `Rank15PolicySearch.kt` `6a074535906c84b075b956a62c8c6d74e2982aee`: signed optional policy, mode/rate-aware gallery and DTW scores. Optional cascade stage 1 takes exactly `topM` scores, ties sorted by label ID; consequently an exact competitor beyond this bound may be omitted. This is documented behavior, not evidence that the omitted answer was disproved. Existing `Rank15PolicySearchTest.kt` blob `210aa9caa889f3d2440b505dd1821bc652ee08c0` enforces stage-1 exact top-16 parity to the frozen Python scoring experiment. No silent cascade alteration in a storage-hit change.
- `Rank15LocalJoin.kt` `6e612c5d68ababc402282aee88903b1b671cb15e`: joins only confirmed distinct local templates, reweights by signed confidence/weight, no repeated-template vote multiplication; public shortlist authoritative. No verified-hit counter input. Target (not implemented): for a given exact token/answer and compatible provenance, total verified hits = official verified hits + only local independently verified events absent from the official event set; a local event already shipped in the official set is not counted twice. The union requires a stable authenticated event identity and matching promotion receipts, not a sum of unverified observations.
- `Rank15LocalDb.kt` `332d4e857d6f9b6e8fc28935963ebae2909b5c4b`: confirmed legacy labeled rows only, mode/rate/label filters, limit 20 by confidence, observation count, time, hash. Observation count is not correct-hit count. Current query does not use `correct_hit_count`.
- `Rank15ObservationArchive.kt` `db4874b202c850732a273704692aa73d5a004b68` and `Rank15ObservationAdvisory.kt` `4fd024dd82dd6e1e5a1e00de57e81f88f751fd96`: separate read-only human hint archive; ambiguity keeps original unchanged. No accepted answer is produced by the advisory lane.

## Boundary and verification

No genuine verified acoustic-label producer/replayable event identity reaches current local ranking. The device writer creates unknown capture rows; v2 labeled legacy rows explicitly lack an evidence key. Do not turn raw observations into hits or wire the signed comparator to an unsupported prior. A verified evidence event, deduplication and compatible signed policy must be established before activation. The official one-table pool contract and phone-local writer are audited separately.

This is source review (exact ranking blobs restored and checked with Git object hashes), not a new Android runtime test or release. No comparator, schema, database, source model or signed policy changed. A focused host collision/replay regression can be run once the Kotlin toolchain is available; no device behavior or recognition gain is claimed from source inspection.
