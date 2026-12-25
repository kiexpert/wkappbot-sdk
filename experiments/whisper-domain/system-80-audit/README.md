# System-only recognition coverage audit — research, no auto acceptance

Goal: assess the user's desired 80% deterministic/no-LLM recognition. **Do not confuse candidate lookup coverage with correct recognition.** The official v3 pipeline is explicitly research-only, with accepted=0; this audit adds no live device/capture, model, inference service, LLM, user audio, automatic acceptance or product changes.

## Actual independent-from-synthetic speech, reused test clips
Five previously held-out actual single Korean syllable recordings from Wikimedia Commons Lingua Libre, CC0 1.0, exact SHA pinned, public source pages recorded in aggregate report. These are existing prior evaluation examples, not new speakers/recordings and may originate from a single recorder. No training or threshold fitting on them. Old top399 reference excluded one label; full database covers all modern Hangul syllables syntactically. The full database contains 11,172 **synthetic-only** reference summaries, not verified Korean human pronunciations; it is the actual runner artifact SHA cedf950525e1640c7569aec924d985073077c7cc9f34105e55cc9320bb3903b0 recovered from prior private backup.

The audit uses existing official source (checkout fe97e7235733f7b5a286df7e820e2379417ee015): portable-deps/pattern_search.Search (weighted stable MFCC and landmark ranking), compact_token_v2 (fixed 256-bit projection), full_compact_index (full bank) and 399 subset selected by prior ranked written frequency table. Full and subset statistics are computed from their reference rows, not test data. This is direct acoustic retrieval, not sequence decoder/ASR; no arbitrary raw audio retention. The code computes tie-aware guaranteed Top1/5 after tie-inclusive 32-candidate Hamming shortlist + weighted spectral rerank, and all-inventory spectral rank as comparator. Diagnostic unique top1 agreement between compact and full spectral is explicitly *review eligibility*, not acceptance, not calibrated confidence. No gate tuned on these five.

## Actual host results

| inventory | labels present | candidate rows | guaranteed Top1/Top5 | diagnostic agreement eligible/correct | actual accepted/abstention |
|---|---:|---:|---:|---:|---:|
| top399 | 4/5 | 5/5 | 0/5, 0/5 | 4/5, 0/4 | 0/5, 5/5 |
| full 11172 | 5/5 | 5/5 | 0/5, 0/5 | 0/5, N/A | 0/5, 5/5 |

Full spectral comparator also 0/5 Top1/5, both inventories. If forced to emit its top candidate regardless of evidence, each yields five substitutions out of five isolated exact reference characters (hypothetical 100% CER, not actual accepted-output rate or sentence CER). No deterministic recognition coverage demonstrated; 80% objective unsupported. Full reference 4,320 distinct compact tokens across 11,172 labels; collisions are real. The 399 unique-agreement diagnostic would mark four wrong candidates eligible, so agreement alone cannot be sufficient confidence.

Both query paths use same 3.84275 seconds total input (converted 16k mono). Timings measured on host after setup, FFmpeg conversion from existing source, feature extraction, compact and full comparator query included in wall (no network, no model or device). Full-bank total wall .58665s, median .11945s, per-clip median RTF .14966; top399 total wall .62336s, median .09647s, median RTF .13724. Aggregate RTF wall/input .15266 and .16222 respectively. Per-clip excess=max(0,wall-duration) zero for both. Cold reference setup full3.38808s, top399 .08812s, excluded from query wall. Conversion process startup variability prevents asserting which path is faster. Not live streaming or Fold5 latency/backlog.

## Existing evidence and next step
- Prior 399 test independent human 0/4 in-vocab Top1/5; one OOV separately; full index inclusion changes OOV not correct rankings.
- Official synthetic tempo 1.25x Top1 354/399, Top5 396/399 and native search-only 22.627 microseconds median are **same-source synthetic derivative** results; not human CER or end-to-end. See tempo-pattern-search/README.md.
- v3 actual local integration 7 packets, 4 candidate reviews, 0 accepted, mixed public/synthetic fixtures, no measured recognition accuracy. See dictation-v3-pipeline/integration-evidence.json.
- No independently held-out Korean true whisper at sentence scale or verified on-device acceptance. No new model downloads or ONNX tests. Practical priority: build/reference actual independently recorded, aligned human pronunciation samples (per-source held-out, quiet/whisper/noise/ordinary), explicitly store validated label provenance, test abstention vs correct total coverage. Preserve raw review-only result while using validated local ASR as a separate path; do not expand synthetic banks or relax confidence expecting 80%. Define denominator including misses and errors, require >=80% correct accepted overall and separately report conditional correctness and timing/excess. Do not claim achievement until genuine held-out evidence supports it.

## Reproducibility
Python 3.12, NumPy 2.3.5, SciPy 1.17.0, FFmpeg, OPENBLAS_NUM_THREADS=1. Use exact previously saved full DB and five public source WAVs, verified via manifest.json inside public asset folder. Every source hash enforced by entry point; download only original CC0 isolated audio via the source file pages, never user audio. Manifest schema array of codepoint, source_page, source_sha256, file, license=CC0-1.0. Source pages/digests present in report.
```sh
cd experiments/whisper-domain/system-80-audit
OPENBLAS_NUM_THREADS=1 python -m unittest -v
OPENBLAS_NUM_THREADS=1 python evaluate.py --db /path/to/full.sqlite --public-dir /path/to/five-public-wavs --output rerun.json
```
Artifacts contain code, aggregate counters/ranks/timing and public source provenance only, no audio, model, raw feature matrices, personal data or actual text corpus. Exact report snapshot records actual measured times; rerun would differ. No remote change.

## Archive and CI
The report is the exact recorded local evidence (SHA256 c7f12cc9e2e4acba058f08cf60f9b424b2c07964211de23174ce49b97a1dcf8d), source checkout retained in report. The asset-free CI regression checks candidate rank/tie semantics, exact archived provenance, aggregate coverage/correctness/abstention and per-row wall/audio/RTF/excess arithmetic. It does not access licensed media, instantiate the real feature bank, download models or run ASR. Actual evaluation remains separate.
