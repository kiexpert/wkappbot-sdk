# R3/R5 — 설거지·주방 소음 유사 조건의 실제 받아쓰기 사전등록

## 경쟁 제품 조사 (공식 문서만, 측정 아님)

[Pickle 음성 통화 도움말](https://pickle.com/help/chat/voice-call)은 통화에서 음성을 서버로 보내어 응답하며 대화에 텍스트가 남는다고 설명한다. [작업 위임](https://www.pickle.com/help/tasks/delegate)은 실제 웹 브라우저와 필요할 때 전화 통화를 사용한다고 설명하고, [약관](https://pickle.com/terms-of-service)은 자체 전화번호/브라우저 작업을 기술한다. 별도 물리 스마트폰이나 내부 소음 제거 알고리즘, 설거지 중 한국어 CER/실시간 지연의 공개 검증 수치는 확인되지 않았다. 본 비교는 Pickle에 음원을 보내거나 가입/통화하지 않으며, Pickle 대비 성능 우위를 시험하는 것이 아니다.

## 자료와 가설

두 실제 비음악 주방 환경음: [Faucet water into sink](https://commons.wikimedia.org/wiki/File:Faucet_water_into_sink.ogg), Stephan/PDSounds 2007, 저자 public-domain dedication, 52.66s stereo 44.1kHz, [원본](https://upload.wikimedia.org/wikipedia/commons/1/19/Faucet_water_into_sink.ogg) SHA256 27f96eb4677dda993d66dc7b01f5fde99f76c0828e2484c265c198e71545c40f (공식 페이지 SHA1도 동일). [Kitchen tidy up](https://commons.wikimedia.org/wiki/File:Kitchen_tidy_up.ogg), Starlite/PDSounds 2008, 저자 public-domain dedication, 깨끗한 그릇 정리 소리, 57.16s mono 44.1kHz, [원본](https://upload.wikimedia.org/wikipedia/commons/e/eb/Kitchen_tidy_up.ogg) SHA256 cce0ec794ef6acc376ded3052db5df3bcfb79024e2c5e49522c7c73a7fab159b. 둘 다 명시된 환경음 원본이고 음악을 요청/수집하지 않았다. incidental speech 여부를 별도 전사하여 검증한 것은 아님. 각 전체 RMS를 같게 맞춘 뒤 중첩한 실험용 주방 소음, 하나의 동시 설거지 실녹음과는 다름. 16kHz mono 변환, 원본 파일/파형 공개 저장 없음.

음성은 이전 승인된 FLEURS Korean test CC BY4.0 실제 일반 낭독. 기존 8개 sentence IDs(공식 ordinary confidence 및 fast pilot) 제외, 새 seed wk-fleurs-kitchen-v1, 4–8초의 고정 4개 서로 다른 sentence IDs, 인식 결과 보고 선택 금지. 사람별 구분 자료 없음, 독립 화자 4명 주장이 아니다. 기존과 동일한 pinned Whisper base multilingual MIT, CPU int8 4 threads, ko, temp0, beam5, VAD off, word timestamps on, previous text off. 정상 청정 원본과 -18dB 전역 디지털 감쇠(자연 속삭임이나 실제 작게 발성한 음성 아님), 주방 합성 혼합 +10/0dB global RMS SNR, 같은 target-absent 환경음 대조를 각각 평가한다. 4개 음성 × 10 decoding conditions, 총 40회. 고정 소음-only 앞 5초 calibration과 별도 6/16/26/36초 오프셋 평가 구간(4–8초; 서로 겹치지 않음). 동일 headroom gain으로 clipping 방지. 혼합 제작시만 clean RMS 사용; 필터는 clean/ref/SNR/ASR 결과에 접근하지 않는다.

가설: 별도 noise-only profile을 적용한 고정 STFT Wiener 근사(512 FFT/Hann,160 hop, profile median PSD, magnitude gain sqrt(1-Pnoise/Pmixture), 하한 0.2, weighted overlap-add)가 원시 혼합보다 CER과 target-absent false text를 줄일 수 있다. 실제 운영에서 별도 깨끗한 profile 획득이 입증되지 않았으므로 낙관적 실험이며 자동 동작 아님. 수치 조정이나 사후 선택 금지. NFC casefold 후 Unicode L/N만 유지한 CER; no-speech/target-absent 분모 0이면 CER null, 삽입 문자 수 및 양성 개수. filter, decode, 합산 지연은 host-only. 다중 소스 실제 공간, mic 이동/반사음, 자연 속삭임, 실제 Pickle/phone 성능은 미검증.

재현: 기존 ordinary confidence [핀](../korean-ordinary-confidence/README.md)과 동일한 test TSV/tar/model 및 pinned venv (faster-whisper1.2.1, CT2 4.9.5, PyAV19.1.0, NumPy2.5.5). 두 환경음 원본 SHA를 검증한다. `python test_evaluate.py`; `python evaluate.py --assets <pinned FLEURS assets> --noise <faucet.ogg and clatter.ogg dir> --output report.json`. 모델 로컬 파일만 사용, 원본 텍스트·음원·인식 텍스트·사람 식별자 및 음성 특징의 공개 저장 없음. 결과는 길이/오류/지연/유효 SNR 등 집계만.

## 실제 결과 (MEASURED)

사전등록 커밋 `3ada526f876e04c8840351d6e7379e27ae970fd6` 이후 40회 실제 추론 완료. 새 FLEURS 음성 4개, 이전 sentence ID 중복 0, 132 참조 문자, 길이 5.82–7.32초. 모든 +10/0dB 조건 설정 SNR과 실제 전역 RMS SNR 일치. 원본 파일 hash 검증 및 두 Ogg의 audio-only Vorbis 스트림/길이/채널 확인; 파일 설명의 환경음 유형에 근거한 시험으로 모든 순간의 incidental speech를 별도로 확인하지는 않았다.

| 입력 | 실제 오류 / 기준 문자 | CER | 호스트 전체 지연 중앙값 |
|---|---:|---:|---:|
| 원본 clean | 10/132 | 7.58% | 1.181s |
| 디지털 -18dB clean | 11/132 | 8.33% | 1.294s |
| 주방 +10dB raw | 19/132 | 14.39% | 1.160s |
| +10dB Wiener | 22/132 | 16.67% | 1.266s |
| 주방 0dB raw | 48/132 | 36.36% | 1.990s |
| 0dB Wiener | 54/132 | 40.91% | 1.281s |

고정 Wiener 적용 후 두 소음 조건에서 모두 오류 증가. +10dB 1개 개선/1개 악화/2개 동률; 0dB 1개 개선/2개 악화/1개 동률. 필터 자체 중앙값 17.5ms/19.2ms. 0dB 일부 decode가 빨랐지만 더 부정확하므로 처리 성능 개선의 증거로 쓰지 않는다.

| 입력 | target-absent 출력 문자 (raw → Wiener) | 출력 양성 수 | 전체 지연 중앙값 |
|---|---:|---:|---:|
| +10dB에 대응한 환경음 대조 | 124 → 303 | 4/4 → 3/4 | 3.760 → 4.079s |
| 0dB에 대응한 환경음 대조 | 281 → 408 | 4/4 → 4/4 | 4.811 → 6.871s |

환경음 대조에는 대상 음성 없음; 정답 분모 0으로 CER 정의 불가. 한 조건에서 양성 비율이 줄었음에도 총 출력 문자는 늘어났다. 모든 문자를 실제 사람 발화가 없다고 독립 확인한 것은 아니며 출력의 의미나 반복 구조를 측정하지 않았다.

**결정:** 이번 noise-profile Wiener는 주방 환경에서 제품 자동 적용 근거 없음. 대상 음성 보존과 환경음 삽입 방지를 분리 평가한다. VAD/음성 강화 후보를 다음 별도 홀드아웃에서 깨끗하고 낮은 입력/강한 잡음/대조군으로 검증하고, 음성 미탐·삽입·지연을 함께 비교할 것. 결과를 본 뒤 Wiener 계수나 신뢰 문턱을 조정하지 않았다. Pickle의 실제 음성 성능과 비교한 시험 아니며 Fold5 실기 또는 자연 속삭임 증거도 아니다.

실제 집계 SHA-256 `03bef048dab533b32ccac74099bf1f806b7025499990437dc1d18d8fb9c08caf`. CI는 asset-free 숫자 fixture, exact SNR 및 복원 길이, 제로 profile 중립성, 실제 보고서 집계/개인 데이터 없는 스키마만 테스트한다. 실측은 고정 공개 자산이 있어야 재현 가능.
