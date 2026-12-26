# Million public synthetic review references (staged runner)
Research only. No change to production/IME/mic/device. The immutable existing rank15
extractor is pinned by source SHA, and the exact onset experiment / extractor harness
SHA are independently pinned. The eSpeak WASM 1.0.2 archive and compiler jars are
verified by SHA256; one setup job compiles once, each shard receives only a small
verified runtime. This is machine TTS, NOT human whispered or natural pronunciation.
The feature-only generated assets are research material pending license and real-human
holdout review, not an APK bundle.

## Stage controls
- PR smoke: one shard, eight distinct planned slots. No automatic advance.
- Manual smoke on main then **manual pilot** on the same exact SHA: four shards,
  25 slots each, all 100 combinations on the *same* '나' text. Exact successful
  official prior run ID, repo/workflow/branch/commit, source/schema and smoke quality
  proof must match. PR evidence cannot serve as manual main predecessor.
- **Full runner dispatch is intentionally unavailable in this first workflow**
  (even if supplied through invalid inputs). After actual CI throughput, resource
  budget, uniqueness and root review, a separate change may enable full with explicit
  budget authorization, verified exact-head successful pilot, max-parallel≤16.
  Full plan/generator/catalog source already supports 256 non-overlapping shards
  4,364–4,365 slots each, 11,172 canonical codepoints×100 planned recipe attempts
  =1,117,200 planned slots. Never count planned slots as generated or learned.
  Full success must show ≥1,000,000 unique successful normalized PCM SHA values;
  feature uniqueness/collision counts are separate. Even that proves machine
  observations, not recognition accuracy. True independent human tests remain a
  separate quality gate.
- Smoke quality: 8 attempts, ≥6 successful unique PCM, ≥4 unique features,
  ≤1.5 worker-s/attempt. Pilot:100 attempts, ≥85 successful, ≥80 unique PCM,
  ≥50 unique features, ≤1.5 worker-s/attempt. These are resource/uniqueness
  thresholds, never real-speech or confidence thresholds. Pilot requires source
  same as successful prior smoke. Full is disabled even when local gate succeeds.

## Managed logical bundle
Per-shard SQLite is immutable after complete, with schema/recipe/script/extractor
and engine identities. Each attempt is explicit and linked to an existing canonical
codepoint; failure status is preserved. Within shard, features dedup by SHA; global
catalog stores compact binary PCM/feature SHA maps and canonical linkage, points to
first immutable content-addressed chunk instead of duplicating features into a new
monolithic DB every version. Global duplicate PCM does not increase observation
count; same PCM with conflicting deterministic feature digest fails closed.
Cross-label PCM or feature collisions remain ambiguous; never become new standards.
The catalog verifies exact expected slots, recipe IDs, every feature blob/hash,
no orphan features, provenance, chunk SHA and schema integrity. Manifest identifies
each chunk file/SHA and catalog SHA. It defines one managed logical dataset;
reusing unchanged immutable chunk by content hash is the future distribution contract.
The initial CI artifacts expire after 7 days: no durable distribution or public
APK asset is claimed, and no complete 323MB package is assembled. Durable release
storage, query-index compilation/mmap, quota, compaction and real-device performance
still require root review and implementation.

No PCM is written to disk: public generated text recipe manifests only, WAV bytes
travel via RAM/stdout pipe, normalized samples erased after feature extraction
(best effort, not secure memory deletion). Only hashes, 192-byte acoustic summaries,
slot/canonical IDs, provenance, statuses and derived timing persist. No user audio
or biometric enrollment, no secret input, no automatic accept or recognition output.
One feature =48 bytes exact 24 sampled rank tokens,96 bytes packed **research**
rise-only onset and48 experimental spectral summaries. No raw audio output.
Full artifacts may only contain these schema-limited feature chunks/catalog/manifest,
not generated speech audio.

## Actual local evidence (not official runner)
Final source_id bb954dac90186d2b898d7b59ccce5241484e1e907c8b7e20cec6cf0bd9c765f8.
Smoke:8/8 success, 8 unique normalized PCM,8 unique features,2.267s worker wall.
Pilot four parallel local processes:100/100 success for same '나',100 unique PCM,
100 unique features,20.166s aggregate worker wall=.20166s/attempt. Estimated
1,117,200 attempts ~62.6 aggregate worker-hours;16 parallel workers ideal ~3.9h,
not guaranteed CI cost/time: startup, retries, artifact upload and data-dependent
variance excluded. With 256 jobs×45min hypothetical timeout ceiling 192 worker-hours,
plus setup/aggregate. Official CI smoke/pilot must confirm. Full NOT launched.
Unit contracts cover exact partition, same-text pilot recipes, cross-label duplicate
PCM/feature ambiguity, invalid source/feature/missing slot, conflicting PCM,
false predecessor. Actual local smoke/pilot data and scalar manifests saved in
private proof only, not committed as research corpus.
