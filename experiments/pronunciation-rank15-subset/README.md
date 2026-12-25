# Existing rank15 pronunciation subset
This is an isolated, synthetic-only experiment for 264 additional Hangul IDs
634–897 derived from the previously curated public trend document. The manifest
contains only numeric IDs and single modern Hangul spellings. IDs 1–633 are not
modified. The old research-only 4/8-byte feature keys are not used.

The feature implementation is a source-level Python port of the existing
`RetrySoundCode.sketch` at SDK commit 3715d97235e2372d28a6c08c7ccfc0fbd2ff3eac,
in `android-appbot/app/src/main/java/kr/kivilab/appbot/ui/DeferredRecognitionQueue.kt`.
It preserves 512-sample Hann frames, 160-sample hop, 128-frame maximum decimation,
the original 8 band edges, power-floor threshold, top-five ranked band indices
and little-endian storage of each unchanged 15-bit code. Kotlin/JVM bit parity
has not been established; this is not a new token or calibrated recognizer.
The default live capture path does not emit these ranked codes.

Each isolated prompt is synthesized using eSpeak-NG normal Korean or the machine
whisper variant, then converted by FFmpeg to 16kHz mono signed PCM16. It is padded
200ms at each end once, then rendered at nominal 1/1.5/2/3/4x with pitch-preserving
atempo. Actual duration ratios, hashes of base/derived PCM, and ranked-sequence
hash/length are recorded. PCM is only in memory; no audio files or raw PCM are
written or uploaded. Machine whisper is not human whisper. Every reference is
SYNTHETIC_ONLY, auto_accept=0. No independent human recognition score is claimed.

The PR/dispatch runner runs 16 shards, each 33 syllables × 5 rates × one mode,
then aggregates exactly 2,640 candidate reference rows. It records apt package
versions and rejects mixed toolchains, duplicate/missing shards, bad spelling,
unexpected IDs, invalid rank codes, broken lineage, or integrity failure.
eSpeak-NG must be exactly upstream 1.52.0 and FFmpeg upstream 6.1.1 as distributed
on the Ubuntu 24.04 runner; apt package revisions are pinned to the chosen
candidate during each install and included in aggregate provenance.

Run local structural tests:
```
python3 -m unittest -v
```
The structural aggregate fixture is synthetic stub data, not a TTS runner result.
A runner success must separately verify all 16 shard jobs and aggregate report.
