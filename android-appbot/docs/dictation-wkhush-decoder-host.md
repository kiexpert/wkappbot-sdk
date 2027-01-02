# Dictation: pure-token wkhush syllable decoder host (`.wkdec`)

The shipped `wkhush_only` dictation path can decode its own acoustic tokens into Hangul syllables
with the pure-token wkhush syllable decoder (`wkhush-decoder-abi/1`). It is the only text source
on the path: no external ASR, sentence model, dictionary or auto-corrector is opened or called.
When no decoder package is installed the path is unchanged (no text, no final, no crash).

## What is wired

- **Contract** (`WkhushDecoderContract.kt`): the fixed ABI names (`wkhush-decoder-abi/1`,
  `wkhush_only_text_v1`, `wkhush-decoder-hotswap/1`, `wkhush-decoder-release/1`), the closed
  config keys, the fixed 1/48 integer score math (ortho penalty 0/10/19/29/38 at λ 0.4, half-even
  rounding, `(score_units ASC, label UTF-8 ASC)` order), the UI-text rule (Hangul syllables
  U+AC00..U+D7A3 only) and the diagnostic `WkhushDecoderStatus`.
- **Strict JSON** (`WkhushStrictJson.kt`): duplicate keys, NaN/Infinity, trailing content and bad
  UTF-8 are refused; the writer emits the canonical form so a non-canonical manifest is detected.
- **Gallery** (`Wk15Gal1Codec.kt`): strict reader for the `WK15GAL1` binary syllable gallery
  (magic/version/flags, label and ref caps, duplicate or non-syllable labels, trailing bytes all
  refused with fixed codes).
- **Decoder adapter** (`WkhushSpanDecoder.kt`): exact lookup (sha256 over the u16le base15
  sequence), coarse 8-sample Hamming shortlist with boundary ties, ±4-band weighted-Hamming DTW24
  on 24 samples (identical to the public `Rank15CandidateSearch.dtw24`), optional 5-bit ortho
  penalty, optional length penalty (`length_lambda_bp`), reject radius, `tie_policy=blank|first`
  and the `drop7`/`base15` codecs. Ties are integer-exact; a blank tie never invents a syllable.
- **Package** (`WkdecPackage.kt`): strict `.wkdec` ZIP reader (exactly `manifest.json`,
  `decoder/rank15_decoder.py`, `gallery.bin`; stored only, no encryption, no comment, no trailing
  bytes, CRC checked, size caps), canonical closed manifest, file hash/byte checks, gallery count
  match, smoke shape and `wkhush-decoder-release/1` pin verification.
- **Install root** (`WkhushDecoderStore.kt`): `state.json` (`active`, `last_good`, `highest`,
  manifest digests), `packages/v<N>/…`, atomic staging and rename, monotonic `highest`
  (no downgrade/replay), verified `last_good` fallback on load (read-only) and stateful
  `rollback()`. A package is smoke-decoded (its own `smoke.expect_text` and a host-derived first-ref
  probe) before it can become active.
- **Utterance decode** (`WkhushUtteranceDecoder.kt`): on the dictation worker, the utterance PCM
  is run through the same native WkHush tracker the capture path uses to find syllable onsets,
  each span is reduced to its 15-bit Rank15 codes with `WkHushRank15Capture.extract`, and one
  syllable is decoded per span. Only Hangul syllables leave this object.
- **Wiring** (`DictationRecognizerComposition.wkhushOnly(decoder = …)`): the utterance decode
  becomes `Observation.Endpoint` (final, archived like any other final, `finals` counts it) and
  the same-worker `LiveWordPreviewCadence` becomes `Observation.Partial` (live row text). With
  `decoder == null` the composition returns `Observation.Discard`, exactly as before.

## Where a package is picked up

The app-private install root is `noBackupFilesDir/wkhush-decoder/`:

```
wkhush-decoder/
  state.json
  packages/v<N>/manifest.json, decoder/rank15_decoder.py, gallery.bin
  incoming/package.wkdec, incoming/release.json
```

At the start of each dictation capture the host (`WkhushDecoderHost.boot`) verifies and installs
`incoming/` when both files are present (the consumed files are deleted), then loads and
re-verifies the active package. A refused incoming package stays on disk and its fixed refusal code
is reported in `decoder_status.last_error`; dictation itself still starts.

## `dictation_status.decoder_status` (MCP JSON only)

```json
"decoder_status": {
  "schema": "wkhush-decoder-status/1",
  "state": "not_started | no_package | active | error",
  "package_version": 1, "fallback": false, "fallback_reason": null,
  "labels": 0, "refs": 0, "codec": "base15", "ortho_lambda_bp": 0, "length_lambda_bp": 12000,
  "last_error": null,
  "counters": {"wkhush_decoded_syllables": 0, "wkhush_blank_spans": 0,
               "wkhush_tied_spans": 0, "wkhush_exact_spans": 0}
}
```

The status is diagnostics only (never shown as recognized text). With no package installed it
reports `no_package` and the shipped `wkhush_only` behaviour is unchanged.

## What is needed on a phone for `finals > 0`

1. a `.wkdec` package (WK15GAL1 gallery + manifest + decoder file) built by the private core
   tooling and its `wkhush-decoder-release/1` pin, placed under
   `noBackupFilesDir/wkhush-decoder/incoming/` as `package.wkdec` + `release.json`;
2. the native WkHush tracker library (`libwk_shorthand_jni.so`, built from the pinned core
   commit) present, since span onsets come from it.

The real-human gallery is data: it is never bundled in this repository.

## Tests

`WkhushDecoderContractTest`, `Wk15Gal1CodecTest`, `WkhushSpanDecoderTest`, `WkdecPackageTest`,
`WkhushDecoderStoreTest`, `WkhushDecoderWiringTest` — synthetic golden gallery/package fixtures
only. The wiring test drives `OfflineDictationPipeline` through the real recognizer composition
and shows live text and a final (`finals == 1`, Hangul only), and the unchanged behaviour without
a package.
