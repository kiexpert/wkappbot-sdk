# 받아쓰기 v3 남은 문제별 1차 논문 조사: 지연·비동기 보정·모바일
확인일 2026-12-25. 논문 원문/저자 기관과 Android·ONNX Runtime 공식 문서만 사용. 아래 성과는 해당 논문의 데이터/모델/기기 조건에서만 성립하며, 폴드5 성능 예측값이 아니다.

## 우선 참고할 논문 5편

| 근거 | 실제 보고값과 시험 조건 | 우리 v3에 적용할 판단 |
|---|---|---|
| Shi 외, Emformer (2020-10-21 arXiv, ICASSP 2021) [논문](https://arxiv.org/abs/2010.10759) | LibriSpeech 평균 지연 80ms 조건에서 test-clean/other WER 3.01%/7.09%. 960ms 조건은 2.50%/5.62%, AM-TRF 대비 디코딩 RTF 상대 18% 감소. | 긴 원음 전체 재계산 대신 상태 캐시·짧은 chunk 연속 처리. 논문의 모델 평균 지연과 우리 폰 화면 p95는 다르며, 한국어·속삭임 검증은 별도. |
| Wei Li 외, Parallel Rescoring with Transformer (2020-08-30 arXiv) [논문](https://arxiv.org/abs/2008.13093) | 스트리밍 1차 RNN-T + 비스트리밍 2차 재점수화 구조에서 순차 LSTM 대안 Transformer가 2차 지연을 50% 이상 감소시켰고 품질 개선도 보고. | 속기/후보 단계를 포그라운드로 유지하고 비싼 검토는 독립 배경 작업. 기존 입력과 후보 revision 유지. 전체 수신 지연 50% 단축이라는 뜻은 아님. |
| Chang 외, Low Latency Speech Recognition using End-to-End Prefetching (Interspeech 2020) [저자 기관](https://research.google/pubs/low-latency-speech-recognition-using-end-to-end-prefetching/) | 일부 가설을 먼저 재점수화하는 RNN-T/LAS 시험에서 200ms 지연 단축. 동일 선행처리율에서 silence 기반보다 100ms 개선. | 문장이 끝나기 전에 저비용 후보 계산 준비, 오래된 결과는 최신 revision과 비교 후 검토 후보로만 연결. 낭비 작업 수/CPU와 지연을 함께 측정. 음성이 아닌 구간을 자동 삭제하는 설계로 받아들이지 않는다. |
| Li 외, SkiM (2022-02-10 v2) [원문 §3.6 표2](https://arxiv.org/html/2201.10800) | 모의 회의 혼합음에서 SDR 개선 17.1dB; 16kHz causal 모델 stride10은 이상 지연 0.625ms, 실제 처리 지연 0.92ms, RTF0.46. 구형 Intel 1.9GHz AVX, iMKL 한 스레드; stride20은 RTF0.23/지연1.54ms. | 긴 구간의 상태 공유가 계산량을 낮추는 증거. 음성 분리 결과를 별도 검토 채널로 실험하고 원본 속기 보존. 폴드5 latency·다중화자 인식률·위치 관측 결과가 아님. |
| Neri·Braun, Towards Real-Time Single-Channel Speech Separation in Noisy and Reverberant Environments (ICASSP 2023, v2 2023-04-17) [원문 §5~6](https://arxiv.org/html/2303.07569v2) | REAL-M 실제 모노 2화자 1436개. 잡음·분리·잔향 단계 비교: DNSMOS-SIG 변화 +0.17(잡음단독)→−0.08(분리추가), early-reflection 타깃 잔향 보정 −0.07로 약간 회복, CSE 개선20.31→21.33. 20ms STFT, 10ms hop은 설정값이지 기기 실행 시간 아님. 참조 원본 없는 실음원이라 품질 지표도 비참조 추정. | 분리/소음/잔향 보정이 품질에 각기 다른 영향을 줌. 2화자 기준 결과뿐이므로 한 번에 수십 명 분리를 보장 못 함. 단계별 검증, 원음 및 미확정 속기 보존, 개선 실패 시 검토 결과만 철회. |

## Android 가속기·모델 초기화: 공식 문서 방향

- 현재 비교 대상은 [ONNX Runtime Mobile](https://onnxruntime.ai/docs/tutorials/mobile/) 문서가 권장하는 quantized CPU 기준, XNNPACK는 지원되는 모델에서만. GPU/NPU EP가 미지원 연산으로 여러 파티션으로 분할되면 오히려 느려질 수 있음.
- [QNN EP](https://onnxruntime.ai/docs/execution-providers/QNN-ExecutionProvider.html)는 지원 Snapdragon Android 기기에서 HTP 등으로 가속하며 context binary로 초기 로딩 비용을 최적화할 수 있다. 폴드5에서 현재 Korean Zipformer INT8 연산 그래프가 호환되는지는 미검증. [ORT 프로파일링](https://onnxruntime.ai/docs/performance/tune-performance/profiling-tools.html)으로 실제 배정 노드·CPU fallback 및 복사 비용 확인. 모델/런타임·지원 노드·결과 차이·메모리 모두 기록 후 판정.
- [Android NNAPI Migration Guide](https://developer.android.com/ndk/guides/neuralnetworks/migration-guide)에서 Android 15부터 NNAPI가 deprecated임을 명시. 장기 최적화의 전제는 NNAPI 고정이 아니라 CPU 기준 + 기기/그래프에서 검증된 가속기. 미지원 가속기를 억지 사용하지 않고 정상 fallback 기록.
- 공개 Korean streaming Zipformer 후보 [공식 sherpa-onnx 온라인 모델 설명](https://k2-fsa.github.io/sherpa/onnx/pretrained_models/online-transducer/zipformer-transducer-models.html)은 검토 가능하나, 현재 검증한 것은 offline Korean 2024-06-24 INT8 모델이다. 스트리밍용 별도 모델의 정확한 라이선스/해시, 실제 16k PCM 입력 경로, 한국어 일반음성·속삭임·혼합어 품질과 배포판 확인 없이 교체하지 않는다.

## 바로 진행할 벤치마크 명세 초안

현재 **호스트** 완료 파일 38개 기준 raw 준비 p50/p95 2.593/10.855ms, 특징 9.513/25.659ms, 후보 검색1.024/4.758ms, ASR 검토60.795/99.821ms, 전체70.273/126.510ms. 초기화는 의존성 2.67s, ASR 모델6.91s, 두 참조 bank37.87s였음. 이는 개별 사전 녹음 구간 처리 시간이고, 입력 프레임 획득부터 표시까지의 실시간 지연이 아니다.

### B1. 실제 입력 시간축과 짧은 포그라운드 경로
- 승인된 기존 공개 음성/합성 fixture의 20ms 청크 순서 재생을 진짜 시간축으로 주입. 100ms legacy 속기 update가 독립 loop에서 나오는지 계측. 0.8/1.5/3s 발언·공백, 정상·1.5배속·잡음/속삭임/겹침 조건. 동일 source hash·입력 재생 schedule 고정.
- monotonic clock으로 청크 도착→raw 표시, 첫 후보→마지막 확정(검토 상태) 각각 p50/p95/p99/max. 처리 시간 단순 합산 금지. 전체 ASR 부담이 raw update를 막는 횟수, 실제 RTF(처리벽시계/음성길이), chunk 누락 수 별도.
- 기준 목표(미입증): 기존 100ms update 주기 안에서 p95 ≤20ms raw 준비 처리, p95 표시 지연은 실측 정의 후 기준 고정. 장문만 전체 버퍼로 재연산하지 않고 고정 frame 단위 증분 토큰화. 미확정 원문/속기 보존.

### B2. 모델 사전 준비와 CPU/NPU
- 30회 독립 process cold start와 warm session 300 구간 이상. ASR 모델/참조 bank 로딩을 각각 분리, cold 표시 지연과 background 준비 완료 시각 비교. 모델/DB/profile 해시가 동일할 때만 검증된 정적 bank/인덱스 재사용; stale cache 거부/재생성 테스트. 외부 media 기록 파일이나 음성 원본 장기 보관하지 않음.
- Fold5 실제 운용 승인 범위에서 CPU 1/2/4 thread 및 지원되는 QNN 등 실제 EP와 비교. 동일 정확도 기준, 처리 p95, peak RSS, 배터리/thermal 추이, sustained RTF, 실제 EP 배정과 fallback을 증거화. NPU 활성이나 속도 향상은 실제 확인 후만 표시.

### B3. 백그라운드 밀림 및 장애 복구
- 100개 동시 도착 및 1~10초 burst, 30~60분 실시간 연속 입력, background worker 1/2/4. 기존 pure-event 검증(capacity16/workers4, raw100/100, 백로그84, 실패6건 재시도, 검토100/100)은 실제 스레드/내구성 근거 아님.
- queue age p50/p95/max, 도착률/서비스율, 실제 capacity 상한, foreground update 지연, deferred/retry 성공·중복·순서 변동·오래된 revision 수. 불가 처리 시 정확히 unresolved 표시; 사용자 원문·속기 삭제 금지, raw token/상대 offset/revision 목록이 누락 없이 보존되는지 대조.
- 앱 재시작·프로세스 종료·배터리세이버·긴 큐·모델 준비 실패·낮은 메모리. 비공개 시험에서 데이터 무손실성 검증 후만 운영 통합; 장기 불러오기 가능한 신원/생체 정보·원본 음성 저장은 범위 밖.

### B4. 분리는 별도 임시 검토 경로
- 2화자 공개 기록 또는 정답 원음이 허용된 기존 혼합물에서 분리 전후 CER/WER, DER, 혼합 구간 미확정률, 원발화 손실률, 단독 음성/잡음만의 부정 대조, latency/RTF. 실제 반사·소음 조건 별도. 초기 2화자에서 통과한 뒤 추가 혼잡 조건 검증.
- 기존 소음 필터 부정 결과와 noise-matched 동일 원음 실험을 구분. 잡음-only에서도 근거리 후보가 나왔으므로 단순 거리/점수는 확정 근거가 아니다. 분리 결과·보정 가설은 사용자 확인 전까지 리뷰 전용; 원본 음향 속기 경로는 항상 유지. 신원/위치/공간 좌표 추정은 이 단계 범위 밖.

**우선순위:** B1+ B3부터 실제 파이프라인 고속화와 보존 증거, 병렬로 B2 냉시작 적중 및 안정성, B4는 별도 실험. 논문 성과에 기대어 현재 결과를 확정하거나 실제 Fold5에서 아직 확인되지 않은 지원 기능을 단정하지 않는다.
