# 익명 동시음성 후보의 인접 구간 연결 시험

**MEASURED / review only / provider NOT approved.** 현재 제품의 단일 익명 스트림에 실제 다중 입력 공급자가 없으므로 익명 별명 자체가 화자 분리나 위치를 증명하지 않는다. 기존 한국어 참조 A/B/A 연속성 실험은 낮은 확정률을 보였고, [겹친 음성 분리](../../whisper-domain/README.md)는 분리 음향 개선과 ASR 오류 개선이 다르며 단일 음성도 둘로 분해하는 사례가 있었다. 본 시험은 다른 녹음으로 인접 겹침 부분이 같은 익명 후보를 연결할 수 있는지 검증한다.

공개 [Zeroth Korean](https://openslr.org/40/) (Lucas Jo & Wonkyum Lee, CC BY4.0), 기존 parquet revision `1fe937899f828af822293d05e086200946088bdf`, SHA `2f6382b902622ede1bf35e5a167a9b06b0f1b8c896e1947324b8b5180fca7502`. 이전 120개 분리 전 연구, 100개 연속성, 8+8개 bus/overlap 선택을 정확히 복원하고 합집합 229개 및 동일 인코딩 해시 제외. 신규 8개 서로 다른 corpus groups에서 각 첫 6초; corpus는 이미 사용된 것이며 모든 연구의 완전 독립성이나 모델 훈련 제외는 보장하지 않는다. 서로 다른 원 녹음 두 개의 동등 RMS 혼합 4쌍, 원음/혼합/출력 모두 일시적 메모리, 실제 대화나 속삭임 또는 현장 녹음 아님. Corpus label은 선택 그룹 분리를 위해서만 읽고 저장하지 않음. 실제 대화 참가자 신원이나 voiceprint 생성 없음.

[ConvTasNet Libri2Mix 16k ONNX](https://huggingface.co/welcomyou/convtasnet-libri2mix-16k-onnx), CC BY-SA4.0, revision `da50e0fa7789356790994bc898290134fef5d42d`, exact SHA in report. 이전 연구와 동일 영어 기반 모델, ONNX CPU 2 threads, runtime1.32.0, NumPy2.3.5. 공개 배포물의 모델·원음·대본 미포함. 사전등록 `9d8b0afacd8297a33cd2f8645a55604a2613914f`.

3초씩 1.5초 hop; 두 인접 창 출력의 같은 실제 샘플 1.5초 절대 Pearson 상관도로 두 permutation 비교. 각 매칭 상관 ≥.5, 평균 margin ≥.15, 출력 에너지 비율 ≥.1, 혼합 RMS ≥1e-5; 고정값이며 보정 확률 아님. 선택과 연결 함수에 참조 음성 없음; 참조 SI-SDR 최적 permutation은 오프라인 정답 채점만 사용. 양쪽 창 두 소스의 SI-SDR가 모두 0 dB 초과인 링크를 별도 질 지표로 표시하며 0 dB가 제품 임계값은 아니다.

| 실제 측정 | 수치 |
|---|---:|
| 두 소스 창 연결 | 8 edges |
| 단순 출력 index 유지의 참조 일치 | 8/8 |
| 상관 연결 accepted / 참조 일치 | 8/8 / 8/8 |
| accepted 중 양쪽 창 참조 SI-SDR 모두 양수 | 7/8 |
| 단일 음성 입력에서 두 출력 연결 오탐 | 2/4 |

절대 위치나 음성 존재 검출 증거가 아니며 상관법이 이번 baseline보다 개선되지 않았다. 약한 한 edge의 최저 SI-SDR는 −2.758 dB. 단일 음성에서도 모델이 내놓은 두 출력이 지속될 수 있으므로 **현 공급자로 두 화자 별명을 부여하면 안 된다**. 12개 창 총 연산 음성 36초(고유 혼합 24초), host separator 합계 9.233초(입출력/상관/ASR 제외), 첫 3초 창 필요. 8개 단일 대조 창은 별도 약 6.04초. 전력·온도·기기 실행·문장 정확도 미측정.

## 향후 인터페이스 제약

승인된 활성 받아쓰기 입력의 route/session generation, 절대 샘플 시작/끝, 분리 후보 2개, 연결 증거와 abstain reason이 주어질 때에만 이전 창과 연결 후보를 만들 수 있다. 현재 근거로는 독립적인 다중 소스 존재 확인이 없어 그 후보를 사용자 표시 track key로 승인하지 않는다. 향후 독립 자료에서 검증된 소스 수/겹침 판정이 제공될 때, generation 단위 임시 local key, 시간 경계, confidence provenance를 별도로 노출하고 불확실하면 익명으로 유지한다. gap/route change에서는 연결을 초기화하고 원문·기존 후보를 보존한다. 약한 소리를 삭제하지 않는다. Mono 동일 샘플 연결은 방향/거리/위치 추정에 쓰지 않는다. 고정 위치, 실명, 개인별 지문 또는 세션 간 생체 추적은 만들지 않는다. 기본 실행이나 제품 경로 추가 없음.

재현: `python evaluate.py --parquet <authorized-pinned-test.parquet> --model <pinned-model.onnx> --output report.json` (NumPy, PyArrow, ONNX Runtime, FFmpeg; actual pinned assets not bundled). `python test_links.py`는 numeric-array unit fixtures 및 저장된 실제 집계만 검사하며 ASR/device/model 재실행이 아니다.
