# 분리 후보별 독립 VAD 활동 근거 — 동일 패널 추가 진단

**MEASURED / diagnostic only / provider NOT approved.** 이전 [source-count review](../source-count-review/README.md)에서 소스 수에 대한 유효 기준이 없었다. 이번에는 각 분리 출력의 독립 speech activity model이 두 후보에서 동시에 음성 활성도를 지지하는지 확인한다. 재검증은 동일 dev 4개 그룹 및 이전 holdout 6개 그룹(같은 10개 녹음, 같은 대조 조건)을 사용하므로 **새로운 독립 holdout이 아니다**. 새로운 결과를 일반화하거나 기준을 실제 제품으로 승인하지 않는다.

사전등록 `2e75d054f27b47c36a050c7ab951cc4c45892a10`. [Zeroth Korean CC BY4.0](https://openslr.org/40/) 및 exact model/noise SHA와 corpus provenance는 이전 실험과 같고 prior report SHA도 고정했다. [Silero VAD](https://github.com/snakers4/silero-vad) MIT, [faster-whisper v1.2.1 bundled v6 ONNX](https://github.com/SYSTRAN/faster-whisper/blob/v1.2.1/faster_whisper/assets/silero_vad_v6.onnx), exact SHA256 `4cbf549b8326f60f80f2536d9eefeb450a9abe83365a098031c89719f1be17d2`. 16k sample rate, 512-sample (32ms) encoder block, 64-sample context and zero state at window start. 마지막 384 samples/3s window는 padding 대신 제외해 실제 93 complete frames만 사용한다. ONNX Runtime1.32.0 CPU separator2 threads/VAD1; NumPy2.3.5. 기존 연구와 같은 원본 mixture RMS의 shared gain/cancellation guard/peak cap 보정, per-output boost 없음. 두 출력 VAD 독립 실행은 **음성원의 독립성을 인증하지 않는다**.

고정 기준(사전등록): 각 window 두 output에서 VAD raw score ≥.5 동시 frame ratio ≥10% 및 연속 ≥5 frames(160ms). 두 인접 창 모두 만족 + 기존 output 연결 성공일 때만 후보 근거. 추가 dev-only grid는 .35/.5/.65 score, .05/.1/.2 ratio, 3/5/8 frames(총27 조합), dev false0/nonzero positive coverage 필요. Raw VAD score는 분리 출력에서 검정된 정확도 확률이 아니며 음성 종류·속삭임·화자 수·위치의 정답이 아님. Holdout에서 threshold 튜닝 없음.

| 조건 | Dev baseline → fixed VAD | 기존 heldout baseline → fixed VAD |
|---|---:|---:|
| equal two-source | 2/2 → 2/2 | 3/3 → 3/3 |
| −12dB weak two-source | 2/2 → 2/2 | 3/3 → 3/3 |
| single | 1/2 → 1/2 | 2/3 → 1/3 |
| PD faucet only | 2/2 → 0/2 | 1/3 → 0/3 |
| silence | 0/2 → 0/2 | 0/3 → 0/3 |

기존 holdout positive 6/6 유지, false links3/9 →1/9. 단일 음성의 분리 중복/파편을 충분히 제거하지 못함. Dev grid에는 zero-false-positive + positive coverage 조건을 충족한 규칙 없음 (`dev_selected_rule:null`); 해당 규칙 분기 전부 보류, 0/6 true와0/9 false이며 개선 아님. 고정 gate는 faucet 잡음 제어의 유망한 **review evidence**일 뿐, 실제 2화자 개수 증명도 아니며 디바이스에서 켜면 안 된다. 후속 검증은 다른 실제 입력 source, 중첩 발화와 비중첩 단일/환경음, 약한 속삭임을 포함한 별도 test split이 필요하다.

50 실제 separator windows, 100 VAD model calls. Host separator33.848s, VAD aggregate including shared gain/array counting1.003s; microphone capture/ASR/Fold5 성능과 무관. Raw output score arrays·음원·전사·사용자 데이터 저장 없음, frame counts/집계만. No new runtime wiring, default or permission change, no identity/location.

재현: `python evaluate.py --parquet <pinned-test.parquet> --model <pinned-separator.onnx> --noise <pinned-faucet.ogg> --vad <pinned-silero-vad-v6.onnx> --output report.json`. `python test_vad.py`는 순수 집계 검정과 실제 결과 contract만 검사한다.
