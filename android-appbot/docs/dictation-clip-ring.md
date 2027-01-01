# Dictation clip ring (local-only audio of the last 100 sentences)

Owner request: `"속기할때 최근 백개 문장의 웨이브 잘라서 엠피쓰리 보관하삼"` (keep the wave of the
last 100 dictation sentences). This document is the contract for the app-private ring buffer that
stores that audio. It must never become an upload, a backup item, or an MCP audio endpoint.

## Where clips live and what may leave the phone

- Directory: `noBackupFilesDir/dictation-clips/` (`AndroidDictationClipRing.directory`).
  `no_backup/` is excluded by Android from Auto Backup, cloud backup and device transfer; in
  addition the directory path is checked to be the canonical child `dictation-clips` of
  `noBackupFilesDir`, and a symlinked directory or file is refused.
- Nothing in this feature opens a network connection, writes clip audio or clip text to a log,
  or adds an MCP tool. There is **no** tool that returns audio bytes.
- `dictation_status` gains one `clip_ring` object with counts and the newest **file name only**
  (a relative name such as `clip-s0-1767225600000.m4a`, never an absolute path, never text):
  `count`, `max`, `total_bytes`, `latest_path`, `latest_at_ms`, `latest_duration_ms`,
  `latest_bytes`, `latest_format`, `dropped`, `failed`, `scope: "app_private_no_backup"`.
  `dropped`/`failed` are queue-drop and encode-failure counts since the app process started. The
  clip `text` stays in the app-private index file; recognized words in `saved_sentences` keep
  their existing `MCP 창 캡처 허용` gate.
- The owner sees and deletes clips only in the app: the Settings card `속기 최근 문장 오디오
  (폰 로컬)` lists the newest 5 clips (time, duration, format, size, text snippet), shows count,
  `max` and total KB, and has one `전체 삭제` button (`settings_clip_ring_delete_all`).

## Ring rules

- Maximum **100** clips (`DictationClipFormat.MAX_CLIPS`), oldest first in `index.json`.
- A clip is stored only when a final sentence is admitted to the private transcript archive
  (`OfflineDictationPipeline.submitToArchive` returns `ARCHIVED`). Rejected, duplicate or
  bracket-remark-only finals store nothing. The archive append and its SQLite write are
  unchanged; the clip is an addition beside them.
- Audio is the sentence's own PCM slice the recognizer decoded (16 kHz mono 16-bit, with the
  existing 5-frame tail and 900-frame maximum: at most 18 s = 576,000 WAV bytes).
- On every save the oldest entry's file and metadata are deleted until at most 100 remain; files
  named `clip-*`/`index.json.*` that no entry references (crash leftovers, a corrupt index) are
  swept; a missing or unsafe file is dropped from the index.
- `index.json` is written atomically (write `index.json.tmp`, flush/sync, rename). All index
  mutations and reads in one app process share one lock, so the capture worker, the settings
  card and a full delete never interleave an index rewrite.
- **Encoding runs outside that lock.** `DictationClipRingStore.save` encodes into
  `clip-<id>.<fmt>.part` without holding the lock; only the temporary-file rename and the
  `index.json` rewrite (plus old-file deletion and orphan sweep) take it. `summary()`,
  `entries()` and `deleteAll()` therefore answer while a slow or stalled encoder runs.
  `sweepOrphans`/`deleteAll` may unlink a `.part` file while an encoder is still writing it;
  when the encode returns, `save` sees the file is gone (or replaced by a symlink/wrong length)
  and drops that clip, so a clip can never reappear after a full delete. A null/failed encoder
  answer deletes its `.part` file immediately.
- **Delete generation (no resurrection):** `deleteAll()` increments a process-wide
  `DictationClipRingStore.deleteGeneration` counter inside the lock. `DictationClipArchiver.offer`
  captures the current generation when it enqueues a sentence for saving. `save` compares the
  generation before every encoder attempt and again inside the lock right before the rename and
  index write; on mismatch it deletes the temporary file and returns null. This drops both a clip
  that was queued before the delete, and a clip whose first (M4A) attempt was running while the
  delete happened and would otherwise have fallen back to a fresh WAV `.part`.
- Metadata per clip (`DictationClipMeta`): `id` (`s<sequence>-<spokenAt>`), `at_ms` (the
  archive entry's `spokenAt`), `duration_ms` (samples × 1000 / 16000), `text` (the archived final
  text, capped at 4000 chars), `bytes` (actual file length), `format` (`m4a` or `wav`), `path`
  (the file name alone). File names are generated from the validated id: `clip-<id>.<format>`.

## Encoding: M4A first, WAV fallback (no MP3 encoder exists in this repository)

The repository contains no MP3 encoder (no LAME, no native encoder, no `MediaCodec` audio
encoder before this change), so bundling LAME was rejected as heavy (extra native code per ABI,
LGPL notice surface) for a local ring buffer. Chosen instead:

1. **Primary — M4A (AAC-LC in MP4)** through the platform `MediaCodec` encoder + `MediaMuxer`
   (`MediaCodecM4aClipEncoder`): 16 kHz mono, 32 kbps (~4 KB/s, ~1.2 MB for 100 × 3 s clips),
   zero APK size growth, no new dependency or license. Input and output buffers are drained in the
   same loop, `BUFFER_FLAG_CODEC_CONFIG` is never written to the muxer, and a clip whose encode
   does not finish its EOS within 3 s (or yields no bytes / no muxer track) returns null so the
   ring falls back to WAV. Codec and muxer are released independently in `finally`.
2. **Fallback — WAV** (`WavClipEncoder`, pure Kotlin, RIFF/WAVE PCM 16-bit): 16 kHz mono,
   32 KB/s (~9.6 MB for 100 × 3 s clips; worst case 100 × 18 s = 57.6 MB). It is written when
   the platform encoder is unavailable or throws, so a clip is still kept rather than lost.

The index records the actual format of each clip. On real devices the primary path is expected;
the fallback keeps the feature honest if a device AAC encoder refuses 16 kHz mono.

## Off the capture thread, isolated from dictation

- `OfflineDictationPipeline` hands `(id, spokenAt, text, pcm, count)` to `onFinalClip` only after
  `ARCHIVED`; the callback is wrapped in `try/catch (Throwable)` so it can never change the
  archived sentence, `onSubmitted` counters, or the capture loop.
- `OwnerOfflineDictation` wires `onFinalClip` to `DictationClipArchiver.offer`, which copies the
  PCM slice (at most 576,000 samples ≈ 0.12 ms copy) and returns immediately. Encoding, file I/O
  and index pruning run on one daemon thread `appbot-dictation-clip`.
- The archiver keeps at most 8 pending clips (worst case 8 × 576,000 WAV bytes ≈ 4.6 MB); beyond
  that an offer is dropped (counted in `clip_ring.dropped`) instead of blocking the dictation
  worker, so the zero-drop audio capture contract is untouched. A queued copy is zero-filled when
  its task finishes.
- Any encoder error, disk error or closed store drops that clip silently (counted as failed);
  dictation continues and `dictation_status` counters stay additive. On stop,
  `pipeline.close()` runs first (it revokes the route and cancels pending finals without
  archiving anything new), then the archiver drains clips already offered and waits at most
  1.5 s for queued saves.

## Code map and tests

- `app/src/main/java/kr/kivilab/appbot/ui/DictationClipRing.kt` — pure JVM core: formats,
  `WavClipEncoder`, `DictationClipRingStore`, `DictationClipArchiver`, summary JSON.
- `app/src/main/java/kr/kivilab/appbot/ui/DictationClipRingAndroid.kt` —
  `AndroidDictationClipRing` (directory/validation, open, summary, deleteAll) and
  `MediaCodecM4aClipEncoder`.
- `OfflineDictationPipeline.kt` (`onFinalClip`, `submitToArchive`), `OwnerOfflineDictation.kt`
  (archiver wiring and close), `DictationLiveReport.kt` (`Inputs.clips`, `clip_ring`),
  `McpServer.kt` (`dictationDetail` summary read), `SettingsScreen.kt` (`DictationClipRingCard`).
- `app/src/test/java/kr/kivilab/appbot/ui/DictationClipRingTest.kt` — 14 JVM tests: ring cap
  and oldest deletion, meta fields, WAV header/bytes, encoder fallback and `.part` cleanup,
  corrupt/missing index and path-escape rejection, full delete, summary answering during a slow
  encoder, delete-during-encode safety, delete during the first encoder blocking the WAV
  fallback, queued clip dropped after a full delete, archiver async isolation, `clip_ring` JSON
  (no audio/text), and pipeline hook (only `ARCHIVED`, slice contents, live-words archive clip,
  throwing callback isolation).
