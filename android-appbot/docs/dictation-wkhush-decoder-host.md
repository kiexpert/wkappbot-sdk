# Dictation: pure-token wkhush syllable decoder host (`.wkdec`)

The shipped `wkhush_only` dictation path can decode its own acoustic tokens into Hangul syllables
with the pure-token wkhush syllable decoder (`wkhush-decoder-abi/1`). It is the only text source
on the path: no external ASR, sentence model, dictionary or auto-corrector is opened or called.
When no decoder package is installed the path is unchanged (no text, no final, no crash).

## What lives here — and what does not

This repository holds the **host**: install, verification, call and status only.

- `WkhushDecoderContract.kt` — fixed names (`wkhush-decoder-abi/1`, `wkhush_only_text_v1`,
  `wkhush-decoder-hotswap/1`, `wkhush-decoder-release/1`, `wkhush-decoder-status/1`), the
  package size caps (10 MiB package, 8 MiB gallery, 64 KiB manifest, 512 KiB decoder file,
  4,096 labels / 262,144 references), the closed 18-key configuration (the legacy 13 keys, the
  additive `nn_topm` 1..64 = default 1 and `nn_pad_units` 0..4800 = default 288.0, and the native
  core's additive `band0_policy` keep|drop = default keep, `miss_penalty` 0..4800 = default 0 and
  `csls_beta` 0..10 = default 0.0) and its stable single-line encoding handed to the core, the UI
  text rule (Hangul syllables U+AC00..U+D7A3 only) and `WkhushDecoderStatus`. The config line is
  the reference `canonical_config_line()` byte for byte: the original 13 keys in fixed order with
  their default values filled in, and the additive keys appended in this order only when
  non-default: `nn_topm`/`nn_pad_units` when either differs from its default, then
  `band0_policy=drop`, `miss_penalty`, `csls_beta` — so a package that leaves a setting out still
  sends the full line the native engine requires, and a legacy default package keeps the legacy
  13-key line.
- `WkhushStrictJson.kt` — strict JSON reader (duplicate keys, NaN/Infinity, trailing content, bad
  UTF-8 refused) and canonical writer, so a non-canonical manifest is detected.
- `WkdecPackage.kt` — strict `.wkdec` ZIP reader (exactly `manifest.json`,
  `decoder/rank15_decoder.py`, `gallery.bin`; stored only, every ZIP flag bit / extra field /
  entry comment / archive comment / trailing byte refused, every byte from 0 to the central
  directory covered contiguously by the three local entries with CRC and size caps), canonical
  closed manifest, file hash/byte checks and the `wkhush-decoder-release/1` release pin. The
  gallery bytes are **opaque** to the host.
- `WkhushDecoderEngine.kt` — the host-side engine interface and its JNI declaration
  (`WkhushDecoderNative`). This is the whole contract with the private core library
  (`libwk_shorthand_jni.so`, built from the pinned core commit).
- `WkhushDecoderStore.kt` — host-owned install root: `state.json`, atomic install, monotonic
  high-water mark, verified `last_good` fallback and rollback, `incoming/` pickup, crash-orphan
  cleanup.
- `WkhushUtteranceDecoder.kt` — utterance PCM → the existing native WkHush tracker onsets →
  `WkHushRank15Capture.extract` span codes → one engine call per span. Hangul syllables only.
  A span runs from 40 ms before its onset to the next onset (the learned syllable end) and is
  capped at the 128-frame gallery ceiling (`MAX_FRAMES`), so syllables longer than the old
  140 ms / 15-frame cut (learned references: median 19, p95 34 frames) are decoded whole.
- `WkhushDecoderHost.kt` — boot at capture start and the `decoder_status` diagnostic.
- `DictationRecognizerComposition.wkhushOnly(decoder = …)` — the utterance decode becomes the
  archived final (`Observation.Endpoint`, counted by `finals`) and `LiveWordPreviewCadence`
  becomes the live row text (`Observation.Partial`). With `decoder == null` the composition
  returns `Observation.Discard`, exactly as before.

The syllable **score / DTW alignment / gallery reading** is not in this repository: it is part of
the private core and is reached only through the JNI calls below.

### JNI contract (`WkhushDecoderNative`, `wk_shorthand_jni`)

```
abiVersion()                                              -> 1 (wkhush-decoder-abi/1)
create(gallery, configLine, expectedLabels, expectedRefs) -> handle | 0 (then lastError())
lastError()                                               -> fixed refusal code
smoke(handle, tokens, orthoCsv, expectText)               -> package smoke + host first-ref probe ok
decodeSpan(handle, codes, out)                            -> out[0] = syllable code point (0 = none)
                                                             out[1] = bit0 exact, bit1 tied, bit2 decoded
close(handle)
```

A missing native library refuses with `decoder_unavailable`; an ABI other than 1 with
`decoder_abi_mismatch`. Nothing falls back to another recognizer.

## Where a package is picked up

App-private install root `noBackupFilesDir/wkhush-decoder/`:

```
wkhush-decoder/
  state.json
  packages/v<N>/manifest.json, decoder/rank15_decoder.py, gallery.bin
  incoming/package.wkdec, incoming/release.json
```

At the start of each dictation capture the host verifies and installs `incoming/` when both files
are present (consumed on success), then loads and re-verifies the active package. A refused
incoming package stays on disk and its fixed code is reported in `decoder_status.last_error`;
dictation itself still starts.

- A crash between publishing `packages/v<N>` and writing `state.json` leaves an unreferenced
  folder above `highest` (and possibly a `.stage-*` folder). Both are removed before the next
  install, so the same version can be installed again.
- A corrupt active package is never promoted to `last_good` when a new version installs: the
  outgoing active becomes `last_good` only when it still verifies. `state.json` with
  `active == last_good` (or a mismatched digest pair) is refused as `state_corrupt`.
- Files are read with a bounded stream (a file that grows after `length()` is cut at its cap),
  and every file/folder the host touches is checked against symbolic links.
- Every file failure — a full or unwritable disk, a corrupt state file, a sealed folder — is a
  fixed-code refusal: `state.json` and the active package are untouched and dictation continues.
- The package is verified (hashes, engine gallery load with manifest label/ref counts, the
  package's own smoke decode and the host first-ref probe) before it can become active, and
  re-verified on every load.

## Official import path (`wkhush_decoder_install`)

A package can also be installed without waiting for a capture to start, through the host MCP
tool `wkhush_decoder_install`. It copies `package.wkdec` + `release.json` from a source folder
into `<root>/incoming/` and then runs the same boot contract as a capture start
(`WkhushDecoderHost.boot` -> `WkhushDecoderStore.bootIncoming()`): the release pin, package
SHA-256, ABI, manifest, decoder smoke and the atomic swap stay in the store; the importer
only moves the two files and reports the result.

Arguments (all optional):

| argument | meaning |
| --- | --- |
| `source` | `workspace` (default): the app work folder `files/work/home`, the folder `exec` writes (its default cwd is `work`). `saf`: a folder granted through `saf_grant` (Documents, Download, ...). |
| `path` | Slash path of the folder holding both files below the source root; empty = the root. Files written by `exec` in its default cwd are under `path: "work"`. |
| `label` | SAF grant label when `source` is `saf` (default `documents`). |

Answer JSON (same five fields as `decoder_status`, plus the full status):

```json
{"ok": true, "schema": "wkhush-decoder-install/1", "state": "active", "version": 1,
 "labels": 3, "refs": 5, "last_error": null,
 "source": {"kind": "workspace", "path": "work"},
 "decoder_status": { ...the dictation_status.decoder_status object... }}
```

- `source` names the folder that was read: `workspace` has `kind` and `path`; `saf` adds its
  `label`. The five top-level fields are copied from the one published `decoder_status`
  snapshot returned in the same answer.
- `ok` is true only when the requested package is active after the call (`state == "active"`
  and `last_error == null`). `version` is `decoder_status.package_version`.
- A refused package stays in `incoming/` with its fixed code in `last_error` and in
  `decoder_status.last_error`, exactly like a capture-start refusal; an already active package
  keeps working (and its version stays in `version`/`labels`/`refs`).
- A missing or invalid source never touches `incoming/` or the active package. Its fixed copy
  code is published the same way a refused package is: the decoder status is read back from
  disk (an active package stays `active` with `last_error` set even after an app restart, when
  the in-memory status starts at `not_started`; a fresh root becomes `error`).
- Malformed arguments answer `{"ok": false, "error": "invalid_arguments", "message": "usage: ..."}`
  without the status fields; nothing is copied.
- Installs and capture-start boots take one process-wide install-root lock, so concurrent calls
  wait for each other and neither sees a half-written `incoming/` pair or a staged folder of the
  other. The install runs the existing boot path, so the next capture start loads the active
  package; a running capture keeps its loaded decoder until it stops.
- Copy-step refusal codes (same names for `workspace` and `saf`): `source_missing` (source
  folder absent), `package_invalid` / `release_invalid` (one of the two files absent),
  `not_a_file` (a folder sits where a file must go), `file_too_large`, `path_invalid` (absolute,
  NUL, `.`/`..`, blank or backslash segment), `symlink_refused`, `not_dir`, `io_error`; `saf`
  adds `no_grant`. Package verification codes are the ones `WkhushDecoderStore` already returns
  (`release_sha256_mismatch`, `sha256_mismatch`, `incoming_stale`, `decoder_unavailable`, ...).
- No switch and no extra limit: with no package installed the shipped `wkhush_only` path is
  unchanged.

## `dictation_status.decoder_status` (MCP JSON only)

```json
"decoder_status": {
  "schema": "wkhush-decoder-status/1",
  "state": "not_started | no_package | active | error",
  "package_version": 1, "fallback": false, "fallback_reason": null,
  "labels": 0, "refs": 0,
  "last_error": null,
  "counters": {"wkhush_decoded_syllables": 0, "wkhush_blank_spans": 0,
               "wkhush_tied_spans": 0, "wkhush_exact_spans": 0,
               "preview_decoded_syllables": 0}
}
```

- `wkhush_decoded_syllables`, `wkhush_blank_spans`, `wkhush_tied_spans`, `wkhush_exact_spans`
  count the **final** (archived) decode only.
- `preview_decoded_syllables` counts live-preview decodes apart: a preview re-reads the utterance
  from the start, so folding it into the sentence count would inflate the numbers.
- The status is diagnostics only (never shown as recognized text). With no package installed it
  reports `no_package` and the shipped `wkhush_only` behaviour is unchanged.

## Before a real package is placed on a phone

With no reject radius set, any span that is not an exact tie
decodes to its nearest gallery label — so coughs, silence and other non-speech sounds can become
a syllable and be archived. "No invented syllable" holds only for an exact tie. Measure how many
syllables silent / non-speech input produces with the real package first, and set an explicit
reject radius in the package config when that count is not zero.

A package also needs the native decoder exports in the bundled core library; the real-human
gallery is data and is never part of this repository.

## Tests

`WkhushDecoderContractTest`, `WkdecPackageTest`, `WkhushDecoderStoreTest`,
`WkhushDecoderWiringTest`, `WkhushDecoderImportTest` — synthetic `.wkdec` fixtures over opaque
gallery bytes and a fake decoder engine. The import test feeds a workspace folder into
`WkhushDecoderImport.install` and checks the answer fields, the `decoder_status` update, the
consumed/refused `incoming/` contract, path/symlink refusals and the `decoder_unavailable`
case. The wiring test drives `OfflineDictationPipeline` through the real recognizer
composition and shows live text and a final (`finals == 1`, Hangul only), the separate preview
counter, and the unchanged behaviour without a package. The engine's own tests (gallery reading,
scoring, smoke, DTW) live with the private core.

### Memory

The gallery is an opaque blob of up to 8 MiB. A load reads it once into a Java `ByteArray` and
`WkhushDecoderNative.create` copies it once into the native engine (2 × gallery, at most 16 MiB
plus the engine tables); the host does not keep the gallery after `create` returns — only the
manifest metadata and the native handle stay live for the capture session. An
`OutOfMemoryError` while installing or loading a package is turned into a fixed refusal
(`incoming_failed` / `load_failed` / `decoder_failed`), so dictation continues on the shipped
`wkhush_only` path instead of crashing.

`WkhushDecoderLiveLibraryContractTest` is the opt-in live-library contract test. With
`WKAPPBOT_WKDEC_LIVE_LIB` (path to the built `libwk_shorthand_jni.so`) and
`WKAPPBOT_WKDEC_LIVE_PACKAGE` (path to an opaque `.wkdec` package) it loads the real native
library for this test only and runs `abiVersion` → `create` → `smoke` → `decodeSpan` →
`lastError` → `close` against the real JNI exports, including the `config_invalid` and
`gallery_mismatch` refusals; `WKAPPBOT_WKDEC_LIVE_SPAN="<codes>=<syllable>"` adds an exact
`decodeSpan` reference check. With the variables unset the test is skipped, so the default
suite needs no native library or gallery data.
