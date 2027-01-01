# Actual Korean teacher speech / acoustic transition diagnostic v1
One new CC BY3 masterTOPIK educational spoken sentence excerpt:
File:집에서 회사까지 어떻게 가요？.ogg, Wikimedia Commons M116657238,
exact source metadata revision and URL in topik-source.json. Attribution:
masterTOPIK, Korean transport lesson (YouTube XbsXdH7Z2_A; excerpt Wikimedia
Commons), CC BY 3.0 https://creativecommons.org/licenses/by/3.0/. The prior
#1629 87+10 source provenance receipts were hash-checked; this file URL and
actual source SHA were absent. Same parent lesson, no independent new speaker
claim or proof of disjoint underlying audio intervals. The four initially
considered ordinary Korean Lingua Libre sentence files were CC BY-SA4, excluded
before audio as instructed; source-manifest.json records that negative result.
No raw audio, PCM, full transcript or protected music retained/exported.

The first permitted source fetch succeeded with exact source SHA1/size, but
diagnostic script incorrectly checked terminal kind=end, causing missing
checkpoint. It was not counted. One explicitly authorized same-source recovery
fixed status=ended, checkpointed exact source and physical frame features before
native diagnostics, and completed. Do not repeat provider fetch to validate
receipt; default scripts display usage, explicit --run only for authorized
reproduction in separate scratch. Actual source 4.368125s, raw SHA
c4d90e40de80fa5300afef3415dda271669959c6c88a66cc831ae425ad99701b,
PCM SHA3380a9de9db83ff3338f3474ede7fcfd4263924d84bf1e34b72b36bd50e290e0.
1/1.5/2/3x actual rate variants from same original, 3x chained atempo.
All four independent low15 extraction parity checks exact (98/88/98/67 codes,
351 total). Each retained Rank15 frame has exact original-or-rate-variant
sample start/end, same 512-sample windows and 160-sample hop, official
decimation and power floor. Physical sidecar frozen before acquisition:
immediate prior full hop relative RMS dB, positive spectral normalized flux,
all-eight-band-down and band log-delta. RISE_PROXY and STABLE_PROXY merely
observed acoustic transitions; cannot label T0 vs reflected continuation,
source separation, syllables or truth in a single mic. bit15 unknown/unassigned
for every frame, original Rank15 code bytes and keys never changed.

Native WkHush exact main4cabf2e CLI 0.3.2 ABI4 SHA
db58ed94da8375696404a145aad221c2502934beb85ba058878cfdfb00420f30,
--shorthand --jsonl --phase0 --fingerprints --stdin --fast. All four streams
terminal kind syllable/status ended. Active native event counts 9/10/8/4 (31),
all native t0 timestamp coordinates overlap at least one exact retained Rank15
frame; not per-frame onset truth. Native CAPI candidate reader SHA
b6c3039315486398874717e6c8baeb9ee9884641617bf5ee321ca7720d9af700
(n_words5, tempo_adapt1, latest-two snapshot, 320-sample feed, resonance/echo
shadow enabled) spawned/emitted 69/55/50/39 (213) actual candidate records.
These are event hypotheses only; the number is not recognized syllables or
confirmed echoes. No field room impulse response, no independent T0 label,
no verified lexical output/hit, no standard, no automatic acceptance/training.
No native per-candidate audio span sketch was exported. Actual source-only
receipt contains whole utterance exact Rank15 frame features and actual native
event/candidate numeric records; unknown flags are preserved. Full current
review pool overlap not checked; do not count as canonical new token rows.

Validation: python verify_receipt.py --run. Exact packed low15 SHA, distinct
rates, retained frame coordinates and event overlap, candidate schema/count,
terminal status, no promotion checked in complete four-rate receipt.

Prior metadata pins for optional explicit reproduction, not duplicated in this
package: kiexpert/wkappbot-sdk commit be109b95495b6e79f32dbab867e98232e2a12b39,
experiments/human-rank15-candidates/20261230/source-provenance.json.gz
(SHA cb08a13a914ebb6c2c5a0c82ebbab880f48ea377313b4431498b4b55cf9006de,
local prior87-source.gz) and experiments/human-rank15-candidates/20261230/delta-10/source-provenance.json.gz
(SHA ec50f820b2c6447d65e5c99bceae5be07b5ddb002cc402630532850b116a272a,
local prior10-source.gz). Six no-argument Python -S script checks pass.
