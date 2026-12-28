# 실제 속삭임과 비음성: stock VAD A/B (검토 연구)

고정 faster-whisper 1.2.1/CTranslate2 4.9.5/ONNX Runtime 1.32.0, base.en CPU int8 2 threads. 실제 기존 공개 발화만 사용: hey-lemon CC BY4.0 [dataset](https://huggingface.co/datasets/hey-lemon/streaming-dictation-asr) revision 1aa347ee84acd5f8c83e8d0e23532c2e170062b6, 이전 독립 반복 연구의 동일 19개(속삭임8, 정상 반복1, 저자 생성 비음성10); Daniel MIT [dataset](https://huggingface.co/datasets/danielrosehill/ASR-WPM-And-Background-Noise-Eval) revision 8661332b248e58ac6c1e21e8e3e7da190a9692e2의 조용한 녹음5(속삭임3, 일반2); 두 공개 코퍼스 각각 한 화자. 모델·음원·참조·metadata 및 stock Silero VAD v6 ONNX SHA256 고정 검증. [Silero 모델 출처](https://github.com/SYSTRAN/faster-whisper/blob/v1.2.1/faster_whisper/assets/silero_vad_v6.onnx). 음악이나 사용자 개인 음성 사용 없음. 비음성은 저자 생성 컨트롤이며 실제 버스/도로 소음은 아니다.

기본 raw 및 stock VAD threshold .5, min silence2000ms, pad400ms를 24개에 각각 실제 실행. decoder no-speech 기준은 양쪽 동일하게 둠. VAD retained duration은 감지기 결과이며 실제 발화 경계 정답은 아니다. 참조 스크립트와 인식 결과를 편집거리로 정렬한다. 임계값 사후 튜닝 없음. 최초 실행이 10개 이후 중단되어 로컬 집계를 보관했으며, 고정 조건 전체 재실행에서 이전 10개 결과·윈도 수·출력 단어 수 모두 재현. 24개 전체 보고서의 각 완료 행은 원문 없이 원자적으로 백업한다.

| 코퍼스/조건 | 원문 단어 | raw 오류 / VAD 오류 | VAD 유지 시간 |
|---|---:|---:|---:|
| hey 속삭임 8 | 931 | 263 / 878 | 42.112 / 496.811초 |
| hey 정상 반복 1 | 141 | 5 / 3 | 60.539 / 61.355초 |
| hey 비음성 10 | 0 | 삽입 103 / 1 | 0.496 / 109초 |
| Daniel 속삭임 3 | 418 | 72 / 73 | 158.169 / 159.209초 |
| Daniel 일반 2 | 284 | 10 / 10 | 121.166 / 121.678초 |

hey 속삭임 7개 악화 1개 동일, 하나는 raw58단어에서 VAD0. raw 8/10 비음성 파일에서 잘못된 출력, VAD 1/10이며 그 1개는 raw가 비어 있었던 새 오류. 따라서 전체 false inserts 개선과 강한 속삭임 손실을 모두 보존하며 기본 gating 채택하지 않는다. Daniel 속삭임은 72→73/418로 유사하므로 단일 기준을 모든 화자에 일반화할 수 없다. WER는 비음성에서 정의되지 않으며 원래 음원, 전사 내용 및 개인 화자 식별 정보는 보고서에 포함하지 않는다. 검토 단계 메타정보로만 사용; 자동 누락/확정/삭제는 금지. 실제 한국어·다화자·노이즈 혼합·Fold5는 별도 검증. 디코드 지연은 호스트 측만 측정.

실행: `python test_evaluate.py` (5 asset-free tests). 실제 실험: `python evaluate.py --root AUTHORIZED_FIXTURE_DIR --inventory ../repeat-validation-fixtures.json --model PINNED_MODEL_DIR --output report.json --checkpoint PRIVATE_AGGREGATE_CHECKPOINT`. 체크포인트는 모델/코드/런타임/fixture 계약이 일치하고 정해진 집계 필드·숫자 불변조건이 검증되어야 재개할 수 있다. 로컬 체크포인트는 신뢰된 로컬 상태이지 위변조 방지 서명 데이터는 아니다. 보고서 SHA256 `55661112f0c6d5f53104426e98cfdb39736916faf3177f0a81f32fb1471d2c58`.

## 7단계 VAD 감도와 저임계값 실제 ASR 탐색

동일 24개 공개 자료에 VAD 임계값 0.05/0.1/0.2/0.3/0.4/0.5/0.65를 사전 지정하여 168개 감지 실행; 유지 비율은 실제 음성 정답이나 인식률이 아니다. hey 속삭임 유지 비율 52.58/47.24/31.40/16.37/9.72/8.48/6.23%이고 비음성 유지 비율 4.87/0.63/0.51/0.48/0.46/0.46/0.00%였다. Daniel 속삭임은 100~99.19%, 일반은 100~99.53%. 감도 탐색 후 0.05/0.1 두 조건을 별도 사전 정의하여 24×2 실제 ASR 실행; raw 및 .5 기준은 위의 고정 실제 집계에서 가져왔고 새로 실행하지 않았다.

| 조건 | raw | stock .5 | .05 | .1 |
|---|---:|---:|---:|---:|
| hey 속삭임 /931 | 263 | 878 | 571 | 630 |
| hey 정상 /141 | 5 | 3 | 5 | 5 |
| hey 비음성 삽입 | 103 | 1 | 49 | 1 |
| Daniel 속삭임 /418 | 72 | 73 | 72 | 72 |
| Daniel 일반 /284 | 10 | 10 | 10 | 8 |

hey 약한 속삭임에서 완전 누락은 해소되어도 오류율 raw28.25%보다 .05 61.33%, .1 67.67%로 악화. .05 비음성에서 raw/stock 모두 비었던 15번 음원에 47개 삽입이 새로 발생했다. 따라서 임계값을 낮추는 것만으로 안전한 자동 처리나 범용 정확도 향상을 주장할 수 없다. 이전 자료 재사용 및 사후 탐색이며 독립 화자/한국어/실기 검증 아님. 기본값 선정 없음. 순수 집계·원문/개인 음성 미포함.

재현: `python threshold_probe.py --root AUTHORIZED_FIXTURE_DIR --inventory ../repeat-validation-fixtures.json --checkpoint PRIVATE_AGGREGATE_CHECKPOINT --output threshold-report.json`; `python threshold_decode.py --root AUTHORIZED_FIXTURE_DIR --inventory ../repeat-validation-fixtures.json --model PINNED_MODEL_DIR --base-report report.json --threshold-report threshold-report.json --checkpoint PRIVATE_AGGREGATE_CHECKPOINT --output threshold-decode-report.json`. Asset-free `python test_thresholds.py`. Report SHA256 retention `6b19a4733228d7b3a9a06da269202860edfe8a1a440653b92e9a43bc3f862ccf`, decode `de522439d49da6a77e4872143a8e6b13fa3cb21389cd08bcf6576fc395a87303`.
