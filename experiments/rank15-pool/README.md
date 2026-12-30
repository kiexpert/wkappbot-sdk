# Rank15 shared main pool DB — release & schema (rank15-pool-v1)

Public snapshot of the shared Rank15 main pool SQLite database used by the Rank15
pronunciation experiments (`experiments/rank15-*`). **SQLite file only — no raw
audio, no PCM payloads, no recordings.**

## Release download (GitHub Release)

Release: <https://github.com/kiexpert/wkappbot-sdk/releases/tag/rank15-main-pool-v1-20261230>
(prerelease, tag `rank15-main-pool-v1-20261230`)

| asset | bytes | sha256 |
|---|---:|---|
| `main_pool.sqlite.gz` | 28,335,015 | `0489e9e94a60249fba4ac0e39f9cd90e6d925fee6fac6013dcc969ab51490c12` |
| `main_pool.sqlite.gz.sha256` | 86 | `sha256sum -c` checksum line |
| `manifest.json` | 5,318 | counts, hashes, `license_note`, `safety_checks` |

Decompressed `main_pool.sqlite`: 102,875,136 bytes, sha256
`f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc`.
The gzip was produced with `gzip -9 -n -c main_pool.sqlite` (no timestamp/filename in
the header). `manifest.json` here is byte-identical to the release asset.

### Download and verify (3 commands)

```sh
curl -LO https://github.com/kiexpert/wkappbot-sdk/releases/download/rank15-main-pool-v1-20261230/main_pool.sqlite.gz
curl -LO https://github.com/kiexpert/wkappbot-sdk/releases/download/rank15-main-pool-v1-20261230/main_pool.sqlite.gz.sha256
sha256sum -c main_pool.sqlite.gz.sha256 && gzip -dc main_pool.sqlite.gz > main_pool.sqlite
```

The decompressed file must hash to
`f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc` (102,875,136 bytes).

## Snapshot contents (2026-12-30 08:32 KST, schema `rank15-pool-v1`)

- **114,575 rows**, unique `sha256` 114,575, distinct labels 3,916.
- Languages: `ko` 110,995 · `en-us` 3,580.
- Noise: `clean` 83,975 · `noisy` 30,600. Mode: `normal` 58,286 · `whisper` 56,289.
- Sources: `espeak-wasm` 109,521 · `espeak-native` 4,770 · `fleurs-ko_kr` 260 · `synthetic` 24.
- 14 origins: WK15OBS2 26,370 · R6_VARWARP 26,048 · R9_SPEECH_SEP 19,795 · R8_F3SCALE 19,536 ·
  R10_VAD_VOCODER 5,744 · R11_3SEG_BYPASS 4,770 · WK15CAN2 4,770 · EN_R1_ESPEAK 3,580 ·
  R7_PREONSET 1,140 · WK15OBS1 962 · IMPULSE_PHASE_LOCK 868 · RHYTHM_PLL 456 ·
  SONG_CODEC_R1 428 · R5_PITCH_CLIP 108.

See `SCHEMA.md` for the column contract and per-origin details.

## Data nature and limitations (read before use)

- **Synthetic 114,315 rows (99.77%) + 260 rows (0.23%) derived from public Google
  FLEURS `ko_kr` real human speech.** The synthetic rows are eSpeak-NG WASM 1.52-dev /
  eSpeak-NG native 1.51 TTS observations and synthetic derivations (time-warp, rhythm,
  song-codec, speech separation, synthetic interference; `source='synthetic'` = 24
  interference-only clips). The 260 FLEURS rows (origin `IMPULSE_PHASE_LOCK`, source
  `fleurs-ko_kr`) are Rank15 sketch frames derived from 20 clips of Google FLEURS `ko_kr`
  (CC-BY-4.0; 6 dev + 14 test bench clips; 20 clean + 240 noise-mix rows). Labels are
  opaque clip keys (`fleurs:<clip_id>`); no audio is included.
  Attribution: **Google FLEURS, CC-BY-4.0** — <https://huggingface.co/datasets/google/fleurs>.
- **Not all synthetic and not a real-human ASR/WER benchmark.** Do not state WER or
  accuracy from this pool as real-human speech performance.
- **No raw audio.** The only BLOB column is `frames_blob` (Rank15 sketch frames, 2 bytes
  per frame, 4–256 bytes; per-row sha256 equals `frames_sha256`); `pcm_sha256` is a
  digest only.
- **No pruning below 1,000,000 rows (100만 건 미만 프루닝 금지).** No pruning, clustering,
  representative selection or deletion below 1,000,000 rows; the only de-duplication
  allowed is the `sha256 UNIQUE` idempotent key (`INSERT OR IGNORE`).
- Tag rule: clean → `noise='clean'` + tags `무노이즈`; noisy → `noise='noisy'` + tags
  `잡음포함` (+ `noise:<kind>`, `snr:<x>dB`).

## Safety checks (all PASS, 114,575 rows scanned)

- `PRAGMA quick_check` = `ok`, `PRAGMA integrity_check` = `ok`, `foreign_key_check` = 0;
  the snapshot's logical content equals the read-only source database (WAL-inclusive
  `sqlite3.Connection.backup()`).
- 0 hits for email, URL, internal path, secret token, public marker and owner PII across
  all text columns and `pool_meta`; phone/RRN regex hits occur only inside 64-hex SHA-256
  strings (false positives).
- 0 audio container magic headers (`RIFF`/`WAVE`/`OggS`/`fLaC`/`ID3`/MP3) in `frames_blob`;
  `frames_blob` is the only BLOB column; 114,575/114,575 `frames_blob` sha256 match
  `frames_sha256`.
- `tags` / `extra` JSON parse errors 0; clean↔`무노이즈` / noisy↔`잡음포함` violations 0.

## Files in this directory

| file | purpose |
|---|---|
| `SCHEMA.md` | schema contract (`rank15-pool-v1`), columns, tag rule, per-origin contents |
| `manifest.json` | release manifest: counts, raw/gzip sha256 + bytes, `license_note`, `safety_checks` |
| `README.md` | this file: release URL, verify commands, limitations |
| `pool_ingest.py` | ingestion/stats helper (`init`, `ingest-ko-r6`, `stats`); no-arg run prints usage and exits 0 |

`pool_ingest.py stats` runs against `main_pool.sqlite` placed next to it (e.g. after
unpacking the release asset here). `ingest-ko-r6` additionally needs the local-only
`experiments/rank15-round5` helper module (not published in this repository).
No `.sqlite` / `.gz` binaries are committed to git — the database travels only as the
GitHub Release asset.
