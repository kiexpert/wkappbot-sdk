# Public synthetic rank15 candidate bundle

One physical read-only candidate asset, 619 Unicode syllable labels and 4,770 unique unchanged original RetrySoundCode observations. The public subset manifest contributes 264 labels and 2,640 native-parity observations. Public basic CV runner #1321 contributes 399 labels and 2,394 reference observations; 798 holdouts are excluded. For 44 overlapping labels, all 264 shared rows are identical in PCM digest and rank bytes. Provenance mask retains both links without duplicate rank payloads. The 264 public canonical IDs are preserved, while the 355 additional spellings have no canonical ID and use bundle-local review ordinals only, not invented standards.

The checksum-pinned 299,504-byte asset contains no PCM, human data, private corpus or holdout. Optional worker APIs expose candidate-only review for a prealigned isolated syllable span; they do not recognize live microphone input, choose or accept a word, or mutate the dictionary. Live capture lacks the required authoritative syllable boundary and default retry path is disabled (retainRetryPcm=false). A separate production integration, with OOV/noise validation, is required before live use.

Reproduce from public generated runner artifacts and verified native attestation:
```
python experiments/pronunciation-rank15-bundle/export.py --public-runner /path/to/subset.sqlite --native-attestation /path/to/attested.sqlite --public-basic /path/to/basic-cv.sqlite --output android-appbot/app/src/main/assets/dictation-candidates/rank15-public-syllables-v2.bin
```
The attestation database is an input, never packaged. The export projects only manifest-approved public rows. Verify printed metadata against committed metadata. No network or phone access is required. Host JVM loader tests exercise the real bundle, corruption, truncation and candidate status. Signed APK inclusion must be checked in release CI; source ZIP inclusion is not APK proof.

# Rank15 observation archive candidate (original synthetic section)
The old WK15CAN2 619-label/4,770-reference bank and 49-label/1,352-word review asset are byte-identical. This separate section of the same logical experimental bundle is not a model or matcher replacement; no startup or active recognizer caller. On explicit review the parser checks SHA, bounds, canonical spelling IDs against the original bank, source/role/mode/status fields and counts. Exact lookup uses only 798 reference observations. Calibration, heldout and sequence observations (164 links) are archived; never used as candidates or future fresh heldout. All 962 links preserve expected synthetic prompt labels, even recorded wrong or unknown predictions, not inferred labels. No active import, confidence, automatic acceptance, or WER claim. Exact duplicates share one code object; all linked label alternatives are retained.
Sources: eSpeak-NG npm1.0.2 GPL-3.0-or-later (https://github.com/espeak-ng/espeak-ng; package synthetic machine-whisper variant is not human whisper); generator repository https://github.com/ianmarmour/espeak-ng.js and https://www.npmjs.com/package/espeak-ng. Actual official npm tar SHA256 01ba93df87f0e8deefd01803a64f299a42b8ded400a5b6673b1ae226b90abc05 equals the generating research metadata; exact package.json confirms version1.0.2 GPL-3.0-or-later, and included LICENSE section 2 limits output coverage to content itself constituting a covered work. Only generated single Hangul syllable prompts and exact existing rank bytes are exported, including synthetic PCM digests (not PCM), requested/observed tempo and generated ordinal. No private row IDs, raw sound, model weights, user transcript, original private source DB or private voice/identity data. No generator implementation, dictionary, voice file, or library is bundled. This is generated acoustic feature evidence, not a legal determination. Other sources excluded.
Format little endian: magic WK15OBS1; u16 object count, u16 link count; object (u8 code count + count*u16 rank values); link (u32 public ordinal, u16 Hangul codepoint, u16 existing canonical ID or 0, u16 object index, u8 source, u8 role, u8 mode, u8 outcome, f64 requested/observed rate, 32-byte synthetic PCM SHA). Hash-pinned data. Exact review API returns only sorted distinct spelling alternatives, with unmatched/invalid empty; never automatically maps or mutates canonical.
Evidence: Kotlin 2.0.20 -Werror, actual JUnit3/3, 962/962 complete parity against exhaustive grouping, 44 cross-label ambiguous review keys, 142 solely archival keys inaccessible to exact review, original count/identity and corruption/size gates. Python actual old verifier plus added strict new asset/manifest digest/size/split and exact package membership passed on an APK-shaped host fixture containing all original public assets, including inflated word SQLite (integrity/FK). No actual APK/AAPT/Android runtime or phone evidence.

## Append-only public human archive extension (2026-12-30)

The same WK15OBS1 physical archive and JSON companion now include a tagged
human section: 100 exact existing Rank15 observations from the committed
`experiments/wkhush-human-tempo-review/pool-append-100.jsonl` manifest.
No new schema, SQLite table, pool replacement, raw audio, private rows,
live caller, word recognition or automatic acceptance. The original 962
synthetic links and 894 code objects remain byte-exact at their original
ordinals and indices. The public 619-label/4,770-entry rank bank and the
49-label/1,352-entry word bank are unchanged.

- Combined: 1,062 links, 994 code objects, 413 distinct spelling labels.
- Human: 20 filename-labelled Korean syllables, 100 rows from 20 source
  recordings and five rate recipes. The 60 human gallery candidates and 40
  same-recording speed diagnostics are unverified observations. All have
  null canonical IDs (zero on disk); no new or inferred canonical ID.
- Source=1, role=GALLERY (60) or DIAGNOSTIC (40), outcome=UNVERIFIED_SOURCE_LABEL.
  The original source=0 links retain all their field bytes. The original
  exact-review index remains 752 keys / 44 ambiguous keys and does not
  include any human observation. An independent explicit human exact-candidate
  lookup exposes only the 60 gallery rows; the 40 diagnostics never participate.
  Neither lookup chooses an accepted answer or changes default recognition.
- All human metadata (source/ordinal identities, original tags, source URL,
  PCM/code hashes, rate and noise-proxy annotations, author and license) is
  retained in the existing archive JSON companion. The metadata's human
  license is **CC BY-SA 4.0** (https://creativecommons.org/licenses/by-sa/4.0/),
  attributed to HappyMidnight; per-record Wikimedia Commons source URLs
  identify the original works. Changes are Rank15 code extraction and
  time-stretch variants, not original sound recordings. Share-alike applies to
  the appended human-derived material, not a claim about the old assets/code.
  The original filename labels and noise proxies are not independent ASR
  ground truth. No research-only Expresso/HFA material is included.

Recreate the exact append from the preceding archive and its metadata/index:

```
python experiments/pronunciation-rank15-bundle/append_human.py \
  --base /path/to/preceding/dictation-candidates \
  --manifest experiments/wkhush-human-tempo-review/pool-append-100.jsonl \
  --output /path/to/new/dictation-candidates
```

Run without arguments in the checkout to reconstruct the exact preceding
archive directly from the current prefix and verify the full current asset
against the pinned source manifest. Archive loader and asset are packaged as
a pair; incompatible old or tampered bytes fail closed. The APK verifier
checks the exact binary, metadata digest, old assets, existing index and
human split, including the AAPT2 materialized word-review SQLite.

This is a source-level review-data inclusion; a signed APK release and
physical installation are separate checks. Pickle's actual canonical
`main_pool.sqlite` was unavailable and is not modified by this work.
