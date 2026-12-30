# Local verified hit review — #1678 comment 8218205194

## Key and count contract

- Keep the existing official reference immutable; local capture/correction remains private. Three tiers are logical tags, not another physical DB/table split.
- Pair equality is codec, language, mode, exact canonical low15 packed bytes and NFC answer (and SHA lookup verified by actual bytes, not digest alone). Mask each u16le word **before** SHA256, not the SHA output. Retain unmodified raw digest and flag provenance. Legacy bit0 is unknown, not verified onset.
- A fresh independent **authenticated aligned receipt** can increment only local verified hits. Experimental and unconfirmed evidence contribute zero. Never count obs_count, inferred answers or whole-text corrections as verified acoustic hits.
- Only with a shared receipt namespace and authenticated identical/disjoint provenance can two source totals be added. Otherwise calculate the count of distinct receipt identities for that exact pair (not sum duplicate receipts). Contradictory pair binding for one receipt blocks that receipt pending explicit adjudication; no automatic answer overwrite. Unknown identity or aggregate-only legacy count makes a combined total unavailable, not a fabricated zero or sum. Expose source counts separately when available, with unknown vs zero preserved.
- Candidate ordering: accuracy_key ascending, valid deduplicated total_hits descending, deterministic tie_key ascending. Retain competing and zero-hit candidates for advisory review, no display or acceptance until qualified. No raw local data or receipts outside device.

## Current implementation audit

- experiments/rank15-pool/rank15-hit-contract-review/pair_hit_proposal_test.py, PR head 2bc522c5, blob e74e399f1afe932cbd61e17beb298fe152f4d1d6, lines99–130 fixture verifier checks source/align fields and forms pair SHA from JSON codec/exact-token SHA/lang/mode/NFC answer; original evidence receipt from codec/source SHA/start/end. Lines137–157 ensure same exact bytes/count, reject conflicting receipt or update exactly once. Not production authentication.
- android-appbot/app/src/main/java/**/appbot/ui/Rank15LocalCandidateWriter.kt, blob a8e62f2ed3e1729ff318c8db4ad98ecc3e5d6b45, lines208–235 actual event identity is process seed/route generation/ordinal and raw digest, not public source/span receipt; captures unknown rows with hits0.
- Rank15LocalCandidateSchema.kt blob f07fa7b46da5cdbf02912043f1ffba3608bb127e lines30–36 unknown must null label/mode/rate and hits0; legacy label must have null evidence_key and nullable correct_hit_count. Cannot prove disjoint or verified identity across sources today.
- Thus actual local verified total JOIN is HOLD until genuine owner-confirmed alignment and authenticated receipt provenance exist. Do not modify the current DB schema or signed search policy on this review comment alone.

Run `python experiments/rank15-total-hits-review-20261230/verify_total_hits.py` for tiny synthetic set-union proof. No files, DB, network, real data or production caller.
