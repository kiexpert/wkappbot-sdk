# Fresh human candidates, 2026-12-30 18:55 KST
Stacked review-only delta against exact #1641 commit 03424958dc89fd8f7787bb87c310382c90d7e6f4; no production DB, new table, deletions, labels or verified hits. Retain existing source provenance and one-table unknown-noise candidate contract.
- Licensed English technical talk (39C3 telephony), 600 seconds, 36 dual-agreement advisory intervals, 144 observations, 3,773 packed codes. No lexical truth.
- Ten CC0 Korean human ordinary pronunciation files from one existing contributor group, 9.392 seconds, 40 observations and 1,611 codes. Source metadata only, not whisper. Commons returned 429 at eleventh download; stopped, remaining sources not counted.
- Two explicit self-recorded human English whispers, CC BY 3.0/4.0 public MP3 player previews (lossy, not lossless originals), 9.484 seconds, eight whole-utterance candidate observations and 497 codes, no text labels or verified speaker identity.
Each observed source interval uses 1/1.5/2/3x, 48 rows per rate; dependent variants are not new independent speakers. Total 192 candidate observations, 5,881 16-bit-packed code positions, 13 distinct raw source hashes. Existing public source receipts record licensing, author attribution and exact hashes. No raw audio, model, full transcript, user or phone data in the PR.
## Exact observed append chain
118378 exact SHA 2651a98d2afa8a995bcfe683a29a6af3915d928f647cb625d22eb419119fb4ad → technical 118522 SHA 4b0494bc5a70c0bf27c81897fda794ab96977d56af5beec58b6cebc2935029e0 → Korean 118562 SHA c2e42e8d4c6fe45dd1e1b72786be79ebedcb4ed35415cd91c087f54a19c0123c → whisper 118570 SHA a1e2ca7ee4671cf46e93042c6112b947f71dee124cd2ee0c2367753afe3a2f73. Every stage replay inserts zero, known source/PCM/frame overlap zero; prior row tuples, metadata, DDL identical, integrity ok/FK0. Independently checked all 192 inserted rows with the current candidate validator and exact final count/code totals.
From pool root, use the batch READMEs / importers and explicit --run or exact pinned arguments, then:
```
python human-candidates-1855-proof/verify_combined.py --run --base /exact/pool118378.sqlite --final /exact/pool118570.sqlite
```
No-argument entry points are usage/pure tests only, not data acquisition. Source scripts under 400 lines. Existing #1641 restore chain remains pinned; no new database artifact is distributed.

## Bounded cooldown recovery at 19:09 KST
After the recorded 600-second cooldown, exactly the two still-uncollected original CC0 files succeeded without provider error. Add 8 tagged candidate rows/348 code positions, no independent new speaker. 118570 → 118578 SHA5bbc6e1fee57955978e0a452ba036f8032645bc0969e57320135ac92ce368e32. Current total new candidates since 118378 = 200 (48 Korean ordinary, 144 technical, 8 actual English whisper), 6229 codes, all previous tuples/meta/DDL exact, integrity/FK pass. See korean-lingua-coda-v3-delta and delta-combined-proof.json. Old 118570 proof intentionally immutable.
Separate OOV finding: ko-human-oov-review checks the ten initial new Korean word recordings without training. Whole-word coverage 0/10, 40/40 speeds OOV; bundled syllable constituent coverage 17/19, full pool19/19. Both exact Kotlin candidate-only and wider research shortlist are not word recognition; genuine alignment/composition path needed. No word accuracy claim or forced expected-label segmentation.
