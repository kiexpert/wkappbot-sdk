# 익명 후보 수 검증 — 혼합 음향 근거의 부정 결과

**MEASURED — NO RULE / provider NOT approved.** 인접 구간 [연결](../overlap-links/README.md)이 단일 화자 2/4에서 두 출력 연결 오탐을 일으켰다. 연결과 실제 소스 개수 판단은 다른 문제다. 소스 수 후보는 원본을 보존하고 불확실하면 익명 그대로 유지한다. 제품 기본 실행·자동 제거·화자 ID·위치와 무관하다.

사전등록 `e231d5b39f37cc5690dfea19c9f29befc7fbd30d`, 고정 입력과 알고리즘. 공개 [Zeroth Korean CC BY4.0](https://openslr.org/40/) 녹음/모델은 이전 overlap-links와 동일 exact SHA/revision. 이전 overlap-links 8개 녹음의 decoded first-six-second SHA와 신규 샘플 겹침 없음. 전체 다른 연구 샘플과 중복 여부나 모델 학습 제외는 미검증. 그룹 10개에서 각각 한 녹음, 4 dev groups(2쌍), 나머지 6 heldout groups(3쌍), 두 분할 그룹 중복0. 그룹 정보/원음/참조/임베딩은 저장하지 않는다. 각 원본 첫4.5초, equal RMS two-source 또는 한 소스 −12dB, single, silence, [공개 PD faucet 소음](https://commons.wikimedia.org/wiki/File:Faucet_water_into_sink.ogg) (Stephan/PDSounds 2007 public-domain dedication; incidental speech 미검수; 정확한 이용 자료는 이전 [kitchen noise provenance](../../whisper-domain/kitchen-noise-pilot/README.md) 및 SHA; 실제 원본은 해당 연구에서 검증된 faucet.ogg). Dev noise offsets0/5초, heldout20/25/30초, 중복 샘플 없음. 실제 원음의 편집·혼합이며 신원 추정이나 자연 overlap은 아니다.

두 3초 창/1.5초 겹침, baseline unchanged output linker. 각 창 두 출력에 mixture-only signed ridge, condition≤1000; 원본 입력으로 fit한 각 출력의 최소 기여 RMS/혼합 RMS, 상대 잔차 최대, 절대 correlation 최대. 보정 확률이 아닌 수치 근거. 후보 27개 grid: 기여≥.1/.2/.3, 잔차≤.2/.4/.6, 상관≤.3/.5/.7. 두 창 모두 만족 + 기존 연결 통과. Dev negatives false0 필수 및 positives nonzero; best dev coverage, tie strict contribution/residual/correlation 고정. 조건 미충족 시 gate를 사용하지 못하고 전부 보류. Holdout 데이터는 grid 선택에 쓰지 않았다.

| 조건 | Dev baseline → gated | Heldout baseline → gated |
|---|---:|---:|
| equal two-source | 2/2 → 0/2 | 3/3 → 0/3 |
| −12dB 약한 two-source | 2/2 → 0/2 | 3/3 → 0/3 |
| single | 1/2 → 0/2 | 2/3 → 0/3 |
| faucet only | 2/2 → 0/2 | 1/3 → 0/3 |
| silence | 0/2 → 0/2 | 0/3 → 0/3 |

선택 가능한 규칙 없음 (`rule:null`). Heldout baseline은 두 소스 6/6 연결, 단일/잡음/무음 3/9 false links. 보류 모두 적용은 0/6 positive coverage, 0/9 false links이므로 **개선된 검출이 아니라 실패한 후보**. 특히 잡음만 두 연속적 출력으로 나눌 수 있어 output independence나 혼합 재구성만으로 사람 둘 또는 실제 음성 존재를 판단할 수 없다. 50회 실제 ONNX 창 연산, 총 separator30.124s host (150s overlapping window sum). ASR/CER 미측정, 실제 모델 출력 identity/location/voiceprint 없음. 독립적으로 검증된 speech VAD + overlap activity evidence가 다음 단계이며, 본 grid/heldout 결과를 이용해 기준을 사후 조정하지 않았다.

재현: `python evaluate.py --parquet <pinned-test.parquet> --model <pinned-model.onnx> --noise <pinned-faucet.ogg> --output report.json`. ONNX Runtime1.32.0, NumPy2.3.5, PyArrow, FFmpeg, exact SHA enforced. `python test_count.py`는 수치 배열 및 저장 결과 계약만 검사, 모델 실행은 별도. no production changes.
