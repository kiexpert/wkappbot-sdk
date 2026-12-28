# 원음·분리음 선택과 인식기 공동 평가

검토 기준: 2026-12-25, 1차 논문 원문/학회 자료. 현재 WKAppBot 결과는 소수 한국어 공개 일반발화 모의혼합으로, 실제 한국어 속삭임이나 스마트폰 실시간 성능을 보장하지 않는다.

| 연구 (학회 원문) | 발표 결과 | 적용 제안 |
|---|---|---|
| [Sato et al., Should We Always Separate? (INTERSPEECH 2021)](https://www.isca-archive.org/interspeech_2021/sato21_interspeech.html) | 분리·향상 과정의 왜곡으로 겹침 발화에서도 ASR 성능 저하가 생길 수 있음을 분석. 추정 SIR/SNR에 따른 원음/향상음 전환으로 개선. | 원음 경로를 유지하고 분리 결과와 독립적인 검토 후보를 제공. 추정 신뢰도는 별도 보정, 잡음 강도만으로 확정하지 않음. |
| [Berger et al., Mixture Encoder for Joint Speech Separation and Recognition (INTERSPEECH 2023)](https://www.isca-archive.org/interspeech_2023/berger23_interspeech.html) | 분리음 외에 원혼합 정보도 인식기에 결합. SMS-WSJ에서 순수 모듈 구성 대비 WER 상대 7% 개선. | v3의 원본 속기와 분리 검토를 각각 유지하고 시간 구간 기준으로 결과를 비교; 장기적으로 acoustic encoder fusion 검토. |
| [Koizumi et al., SNRi Target Training for Joint Speech Enhancement and Recognition (INTERSPEECH 2022)](https://www.isca-archive.org/interspeech_2022/koizumi22b_interspeech.html) | 강화 정도를 보조 입력으로 조절하고 인식 손실과 공동 최적화. 비교 모델 대비 WER 상대 4.0%, 5.7% 감소. | 강도 자동 선정은 음질 점수가 아니라 실제 인식 오류 대조군으로 평가. |
| [Ravenscroft et al., Transcription-Free Fine-Tuning of Speech Separation Models for Noisy and Reverberant Multi-Speaker ASR (INTERSPEECH 2024)](https://www.isca-archive.org/interspeech_2024/ravenscroft24_interspeech.html) | 사전 학습 ASR 인코더 표현을 이용한 손실 및 guided PIT로 분리 모델을 조정; 신호 수준 손실과 비교해 WER 6.4% 개선 보고. | 실제 한국어 속삭임 전사 데이터가 부족한 경우에도 공개 라이선스 음원으로 표현 수준 적합성 비교 가능. 실제 모델 훈련·라이선스 검증은 별도. |

## 현행 v3 다음 독립 평가

- 기존 4쌍 자료로 임계값을 최적화하거나 재사용하여 독립 일반화를 주장하지 않음. 별도 화자/환경의 공개 허가 자료에서 준비용과 시험용을 분리한다.
- 동일 음원에 원음 baseline, 고정 FFT 배경 보정, 공유 이득 및 부호 보정한 분리 검토 경로를 비교한다. 단독, 겹침, 비음성, 심한 잡음(-5/0/+10dB)과 실제 자연 발화 대조군을 유지한다.
- 각 경로의 CER/WER, 잘못된 음성 생성 수, 누락, 지연, 원음 대비 음향 지표를 각각 기록한다. 원음/분리음 중 하나를 고르는 규칙은 참조 문장을 보지 않고 평가하며, 신뢰도가 불확실하면 둘 다 검토 상태에 둔다.
- 기존 녹음은 수정/삭제하지 않으며, 익명 세션 구분만 사용한다. 구현 전 논문의 보고값을 우리 제품 결과로 인용하지 않는다.
