# WKAppBot dictation pipeline v3.0.0-research

Research-only offline structured packet that connects existing feature candidates, an explicit optional synthetic whisper reference bank, a conservative noise-domain reference bank, the existing anonymous routing contract and an optional independent ASR review. No microphone capture, live device control, hard audio deletion, model training on query data, identity, physical/source position or wave separation. No production app modifications. Never auto-accept or auto-commit; original source remains with caller. This is not an audio recording service.

## Stages and contracts

1. **Input and time.** Caller supplies an authorized PCM16 mono 16 kHz file segment and relative start offset. Clip length comes from sample count (rounded upward in milliseconds). Mode, language, noise and overlap are caller hints, never measured facts. No microphone route, stereo, phase, motion, spatial or actual capture timestamps inferred. An unsupported/corrupt input is rejected explicitly; no media is modified.
2. **Raw shorthand.** Existing legacy 100ms energy/sign shorthand appears intact in packet/display; an approximate version-2 compact acoustic token may accompany an eligible short Korean segment. No raw PCM or source filename in the packet. The compact token is a feature sketch, not a unique identity or confidentiality guarantee. Full reference profile digest pins source configuration and DB hash; distances have no calibrated confidence.
3. **Feature and candidate path.** Fixed 399-label six-speed stable input DB, optional four noisy normal reference templates per label using disjoint ambient training spans 1–3s only. Optional independent synthetic whisper-variant reference inventory (399 existing eSpeak ko+whisper WAVs and verified hashes), reference-only normalization, optional equivalent four noise-matched templates; real whisper accuracy unverified. No audio is generated here. Domain blind across references, tie-inclusive 32-Hamming shortlist and weighted spectral ranking. No SNR oracle. Out-of-scope or uncertain segments remain review-only, candidate search omitted if overlap/noise-only hint/unsupported language/long segment (>1.5s)/unavailable whisper bank/unsupported features. A candidate is not a recognized word. Ordinary and whisper experimental bank selection follows an explicit caller mode hint, not inferred whisper detection.
4. **Anonymous routing.** Reuse existing `wk-anonymous-speaker-study/routing_contract.py` at 670cea1. An explicit caller group/confident hint may use a session-local registered anonymous line `화자 N`; the packet still states confidence_verified=false. Unknown, overlap, noise-only hints and unregistered/uncertain groups stay unresolved/익명. No matching or identity across sessions; router clears references after each CLI invocation. No inferred diarization.
5. **Separation and microphone fusion unresolved.** Source separation is always not_measured; no waveform splitting, phase separation, microphone-array fusion or spatial localization. Overlap remains a single uncertain source interval and raw shorthand; never clone it into two claimed speakers. Optional spatial field only not_measured/unresolved.
6. **ASR fallback.** Optional local sherpa-onnx Korean Zipformer INT8 review, exact version and all model hashes verified against pinned prior result. Only Korean hint enters this model. Unverified language/noise-only hint withheld; other cases may produce separately marked ASR review text/empty. Never reconstruct or accept text from candidate matching.
7. **Structured packet.** JSON schema `packet.schema.json` rejects unexpected fields/physical coordinates/identity/auto-commit. Timestamps relative only, raw token/schema/version, top candidate ranks including ties, uncalibrated distances with confidence=null, group hint/unresolved state, noise/overlap hints, route/evidence and explicit spatial unresolved. No accepted text, raw audio, persistent identity, or user data. Packets validated before write.

## Portable dependencies and fixture provenance

No dependency location is inferred from this checkout. Pass three explicit dependency trees: `--feature-deps FEATURE_TREE`, `--pilot-deps PILOT_TREE`, `--routing-deps ROUTING_TREE`. `dependency-pins.json` declares SHA256 for every imported local research module; the CLI validates all twelve files before importing from exact paths. Reference commits: feature 4b344daeb224ee467d193c2dcda354ac96be7db2, pilot 7c303c6fb3aed828f866aa224adb2db1db95c091, router 670cea108de053d52c03723c98330747c34acda1. The twelve exact source-only modules are included under `portable-deps/{feature,pilot,routing}`; no audio, data, transcripts or assets. Set the explicit roots to these directories or another exact matching copy. Only pinned subpaths are required, and roots need not be siblings. The actual CLI imports shorthand/feature functions only and never runs synthesis.

The optional actual-audio test needs NumPy 2.3.5, SciPy 1.17.0, FFmpeg, jsonschema 4.26.0 and optionally sherpa-onnx 1.12.40. Supply authorized assets explicitly; none are bundled. Previously tested actual assets: 399 existing synthetic ordinary and whisper WAVs, CC0 public bus/fan, CC0 isolated Korean and CC BY4.0 public English whisper. The optional Korean Zipformer 2024-06-24 INT8 review uses model cards Apache-2.0; the supplied review spec pins all model hashes. No model weights, raw media, user data or actual transcripts redistributed.

## Asset-free CI

`python -m pip install jsonschema==4.26.0` and `python test_schema_fixture.py`. The intentionally illustrative packet has dummy zero reference hashes and no speech transcript or real source path. Validates JSON schema, rejects identity/coordinates/raw-audio/automatic-accept fields, checks all twelve bundled source pins, and executes CLI help without research dependency trees or audio assets. This is schema/entry-point QA only, not audio evidence.

## Optional actual local integration (no media in repository)

Set the following variables to authorized local dependencies and assets, then:

```
OPENBLAS_NUM_THREADS=1 python integration_test.py \
 --feature-deps "$FEATURE_TREE" --pilot-deps "$PILOT_TREE" --routing-deps "$ROUTING_TREE" \
 --db "$REFERENCE_DB" --normal "$NORMAL_DIR" --whisper "$WHISPER_DIR" \
 --bus "$BUS_WAV" --fan "$FAN_WAV" --public-whisper "$PUBLIC_WHISPER_WAV" \
 --public-human "$PUBLIC_KOREAN_WORD_WAV" --asr-model "$ASR_MODEL_DIR" \
 --asr-spec "$ASR_PIN_SPEC" --output "$LOCAL_PACKET_OUTPUT"
```

Source files and actual packet output remain local. Omit both ASR options for no-ASR review. The fixture test verifies authorized public source hashes, constructs temporary edits of existing audio, and invokes the actual CLI. Actual 7/7 schema/route/group/raw/acceptance checks passed twice, including a rerun from an unrelated working directory with the exact pinned source files copied into non-sibling trees, zero auto-accepted. Only sanitized counts in `integration-evidence.json` are included; actual packet output excluded from release/PR. This is routing/integration QA, not ASR accuracy or separation QA. Runtime processing time host-only; noise and whisper reference construction excluded.

`python test_packet_edges.py --feature-deps "$FEATURE_TREE" --pilot-deps "$PILOT_TREE" --routing-deps "$ROUTING_TREE" --db "$REFERENCE_DB" --source "$EXISTING_SHORT_WAV"`: actual existing clip exercises unverified grouping, optional whisper fallback, session reset and invalid packet rejection. PASS. No generated media in repository.

Experiment limitations: earlier matched noise bank success used same synthetic source and same environmental recordings on disjoint segments; real speaker and unseen-environment generalization unproven. The separate whisper bank is synthetic and does not demonstrate true whisper recognition. Production capture, device lifecycle, latency, diarization, segregation, IME, microphone fusion and actual correction loop remain separate tasks.
