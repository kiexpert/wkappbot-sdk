# Verified compact append reader and existing representative optimizer bridge

**Trigger → action.** When an immutable compact append pack and its original archives are available, stream the existing format directly instead of expanding a second full normalized JSON file or creating a new database. Preserve every observation and tag, retain original paths/offsets and all exact duplicate-content lineage. The adapter has no canonical writes, deletion, hit increment, label promotion or new sort algorithm.

## Format and provenance

Consumes the established `WKHUSH-PRIVATE-APPEND-BUNDLE-v1` compact format emitted by `compact_index.py`; it does not import or run that writer (the writer has output side effects). The existing compact struct `<BBIBBHqH32s32s32s` is reused exactly. Source archive/member indices, original 1-based line pointers, event type, noise flag, validity/duplicate flags, packed offsets/lengths, 32-byte candidate/observation/content keys are checked against the original source rows. Verify manifest-declared digests of compact gzip index, unified packed u16le byte file and every original ZIP, exact ZIP member ordering, original vocal frame asset and member digests, all original frame bytes/hashes and valid sequence in the verified rank15 core. The reader reconstructs key namespaces exactly as the original writer and checks duplicate identity consistency and shared offsets. Nonduplicate frame slices must be contiguous, even-aligned, bounded, and fully cover the packed file. Null windows require zero bytes, null frame hash and offset -1. Duplicate contents share exact bytes, not only a similar acoustic code. A mismatch raises ValueError; no report is exported until the stream is fully consumed, original artifacts rehashed and aggregate totals agree. The manifest must be the trusted original; verify its external hash independently if needed. This verifies the declared original assets, not source authenticity beyond that trust anchor.

The original archive formats supported are `historical-vocal`, `technical-speech` and `technical-speech-extension`. Use the archive paths in `source_archives` order from the manifest. Original source archives remain mandatory because compact index alone does not include full metadata or original frame hashes. No raw audio is accessed, fetched or created. No private IDs or local paths are embedded in this source. `CompactReader.rows()` yields original row metadata plus the exact original packed bytes; `reader.audit` is available only after the iterator ends successfully. The direct optimizer retains only sampled 24/8-element vectors and the minimal metadata in memory, not a normalized file or duplicated full JSON corpus. It uses the existing `cohort`, `full_group`, `threshold_group` unchanged, so default full mode means exact within its sampled cohort, not every original row comparison. The `verify` mode writes aggregate metadata only. Representative output contains acoustic stratum and candidate IDs; keep it private (not a public repo asset).

### Source-family constraint

All observations are explicitly unverified, no lexical target/canonical ID. On technical speech the adapter uses the exact original source PCM hash as the grouping key and preserves source URL/PCM hash for explicit source mapping if doing independent held-out QA. Same recording may have different clips/hashes, so a true source-disjoint study must map them to a common original recording. Historical vocal data has incomplete per-recording source locators (actual 55,630 of 80,071 missing); use the entire original vocal archive as a conservative source family, separate the event type and rate/noise strata, do not split composite conditions across train/test. Multiple archives with overlapping source recordings need an explicit common family mapping before any held-out study. Verification and representative selection here are not a trained/tested ASR or speaker identity benchmark. No speaker/label guessed from event type, locale, tags, or synthetic augmentation.

## Run and verify

From repository root, with `experiments/rank15-representative-opt` (PR #1584) installed and pinned `rank15-expansion/rank15_core.py` (Git blob `a4ea4ad21627554416d493d0aeb4e0330c14fe61`):

```sh
cd experiments/rank15-compact-adapter
python test_compact.py ../rank15-expansion/rank15_core.py
python compact_optimizer.py --core ../rank15-expansion/rank15_core.py \
  --summary /path/to/compact-summary.json --index /path/to/compact-append-index.bin.gz \
  --frames /path/to/all-unique-rank15-frames.u16le \
  --archives /path/to/original-source1.zip /path/to/original-source2.zip /path/to/original-source3.zip \
  --output /path/to/new-private-report.json
```

Requires Python 3.11+ and NumPy; standard ZIP/gzip/hash/struct reader; no DB engine/compiler needed. For direct representative experiment add `--mode full --cohort 64 --budget 4` (or explicit `--mode threshold-experiment --threshold 150`). Existing rank15 comparator remains exact; no labels promoted and no original rows discarded. The output must be a fresh path, cannot alias any input. If validation fails, retain originals and investigate the mismatch; do not rewrite manifest checksums to hide errors. Source archive input ordering is explicit and validated, not inferred from path names.

## Actual validation (private technical/vocal evidence, aggregate only)

- All 96,276 compact rows matched immutable original archive/member/line provenance and original packed frame data. Unique candidate/observation IDs 96,276; valid 96,206; empty 70; exact PCM+code content duplicate offsets 3,147; unique content 93,059; stored u16 codes 1,241,317; observed u16 codes 1,295,315; distinct frame sequence hashes 91,064; explicit noise-augmented records 15,262. No confirmed hits/canonical insertion.
- Full source verification ~8.99 s on the cloud Linux host (initial run). Direct existing exact medoid cohort selection revalidated full stream, loaded 96,206 sampled vectors, produced 212 representative IDs across 54 acoustic strata in ~22.35 s end to end. No full normalized spool written. No recognition accuracy claim, no actual source-disjoint model training, no pruning. Representative results are research-only.
- Five synthetic test suites pass: valid/duplicate/null, completely empty index/binary, eight malformed offset/size/pointer/identity/truncated/trailing cases, wrong archive or frames digest, optimized Python (`-O`) no-overwrite guards and direct CLI. Aggregate evidence holds on original private asset; test fixtures include no user data.
