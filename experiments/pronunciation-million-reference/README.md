# Public synthetic pronunciation reference runner / qualification
Research only: no production dictionary/IME/microphone change, no user audio,
no automatic lexical acceptance. Existing canonical standards and historical
verified references remain immutable. Machine TTS observations are not independent
human speakers or true human whisper accuracy.

## Staged runner
- PR smoke: one shard ×8; manual main smoke → same-head manual pilot four shards
  ×25, the same canonical 나 across all100 requested voice×rate×pitch recipes.
- Qualification: manual main only, four actual planned residue-v2 shard IDs
  0,65,130,195 (4,365+4,364×3=17,457 slots). Their union covers every11,172 modern
  Hangul syllable, all19 initials/21 vowels/28 finals and all100 recipes.
  Each stable slot ID = canonical ordinal×100+recipe. Full partition is now
  slot modulo256, no overlap; full has never been dispatched. Qualification
  chunks preserve planned full shard identities and may be reused by a later
  reviewed compatible import, not automatically.
- Qualification predecessor is frozen official pilot51922319192, exact source
  bb954dac90186d2b898d7b59ccce5241484e1e907c8b7e20cec6cf0bd9c765f8,
  main5abfd369bde864c1a2a8a82117fcd4847df43d7c, exact downloaded inner manifest
  SHA5a28b592653d3b49514260783e3909f36ae6a651245e4948ad13b8339c623f28.
  It proves 100/100 viable/distinct machine PCM+features. Workflow independently
  verifies actual completed successful repo/workflow/main/event/head and artifact
  before qualification. All feature-generation core AST hashes and Kotlin/JS source
  hashes are pinned against that pilot, plus exact100 recipe tuple. Old pilot
  proof is reusable solely for unchanged feature semantics, not human accuracy.
- Full workflow dispatch NOT available, max parallel4, no auto advance.
  Full1,117,200 planned attempt slots exist only as future reviewed generator plan.
  Do not count attempts, duplicates or transformed waveforms as independent human
  observations, or prioritize reaching an arbitrary record count over quality.

## Provisional collection → selection (before any managed import)
Shards are temporary feature-only SQLite artifacts (2-day retention on qualification);
WAV never on disk, only in memory transport; no user input/biometric enrollment,
no protected music. Normalized PCM SHA and 192-byte summaries, canonical/recipe/
source links and statuses persist provisionally. Exact digest collisions become
one feature observation lineage, not inflated diverse references. Invalid/no-rank/
synthesis failures and redundant region counts reported; temporary full catalog
is not uploaded for qualification. Existing verified DB not touched.

Per canonical, structurally plausible rank/onset/spectral evidence first; exact
cross-label PCM/feature collisions excluded from unambiguous lexical pool but kept
as a shared synthetic acoustic ambiguity class with all candidate canonical
labels and counts, one valid feature blob or metadata-only when invalid. These
are not verified human homophones or proof of noise; no forced unique label.
The selector greedily maximizes newly covered distinct acoustic region members,
stable tie-break by slot, no quota or artificial inflation. Exact duplicates are
counted in covered observation metadata but do not receive multiple feature blobs.

Research distance proxy: .5 normalized Hamming rank15 bits across24 samples,
.3 packed onset normalized L1, .2 six-section spectral L1. Query rejection radius
p90 higher nearest-train score in the prior official pilot 80 train/20 dev (recipe
mod5 split). Actual query radius0.14059436274509804, 19/20 dev positives covered.
Predeclared coverage-radius factors1/.75/.5/.25; choose fewest representatives
from prior train that preserves full prior dev query-radius coverage; fallback no
prune if none. Actual train selected15/26/49/75, all19/20 prior dev, chose factor1.
No official qualification heldout tuning. The collection yield projection is not
a selected-representative count projection: compression is nonlinear as variants
increase. Never duplicate features to meet 1M.

Independent QA (machine only): 64 isolated labels at non-gallery requested
rate/pitch/voice, 12 OOV multi-syllable/English/digit inputs, 4 generated nonspeech.
Exact normalized PCM overlap excluded, results report counts. Compare all eligible
provisional vs selected representatives: known top1 loss≤1, top5 and true-label
radius coverage loss≤2, correct query-radius match loss≤1, strict top1 and correct
query-radius match both ≥80%, ≥50 known and ≥12 OOV nonleak, zero wrong known
or OOV false candidate. Aggregate quality AND selection gate must pass. Query score ties abstain,
no forced acceptance. This is an acoustic proxy, not final transcription CER
or calibrated confidence. Coverage of collected observations alone is not success.
Collection gate additionally records actual uniqueness yield vs 1M projection
and per initial/vowel/final/voice/speed/pitch counts, shard and catalog bytes.
A failed selection gate archives candidate status only; a failed collection gate
blocks larger-scale review but does not delete evidence. active_import_allowed=false
always; even a passed qualification needs separate review.

## Versioned current token status
Schema v1: standard 표준 (existing immutable, new_standard_created=0);
representative 대표 (both aggregate+independent gates pass AND the individual
region has a unique correct independent verification_count>0, still review_only);
collected_candidate 수집 후보 (provisional/failed quality gate); ambiguous
모호 (exact shared synthetic class, no forced labels); excluded 제외
(failed/invalid/covered/redundant aggregate provenance/counts only).
Qualification final output selected-only review SQLite and manifest: each kept
representative/candidate row carries canonical ID, recipe/slot/chunk, PCM/feature
SHA, source/schema, covered distinct/observation counts, maximum/mean regional
distance and independent unique correct verification count, confidence=NULL
(uncalibrated). Shared ambiguity metadata+one valid shared blob; excluded/redundant
new feature blobs absent in final output. Prior verified refs are unchanged.
No production active import, publication of user recordings, or feature ambiguity
resolution via identity.

## Actual evidence before qualification
Prior official main pilot51922319192:100/100 successful, unique normalized
PCM/feature SHA, same text 나, 9.2886 aggregate runner-seconds; official smoke and
all eight related checks passed. Local 64 stratified actual qualification samples:
64/64 unique PCM/features,16 initials/18 vowels/24 finals/53 recipes, no raw.
Local negative prior policy: 100 same-text refs→16 reps nominal100/100 collection
coverage, but 16 novel requested 나 queries correct within query radius 12→7 and
16 OOV/nonspeech false candidates3→2. Exploratory repeated after dev-only radius
freeze 12→8, false3→2. BOTH FAIL independent noninferiority/OOV guard.
Not a qualified representative set; no active import. Real all-label qualification
will test the exact frozen policy, preserve negative outcomes, and report actual
selected vs provisional coverage and OOV results. Full dispatch remains unavailable.
