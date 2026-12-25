# ASR 단어 확률 보정 (연구 전용)

현재 v3/받아쓰기에 적용 가능성을 측정하는 독립 연구다. 제품·전화기·권한을 변경하지 않았으며 자동 확정 기능은 없다.

## 연구 근거

- Jia & Van hamme, [Leveraging Beam Search Information for Confidence Estimation in E2E ASR](https://arxiv.org/abs/2607.29299), 2026-07-31, IEEE OJSP. SR-CEM은 빔 탐색 후보 점수와 순위를 이용한다. 저자 논문의 영어 단어 수준 ECE 1.67%→0.35%, MCE 17.91%→8.17%는 해당 평가 조건의 수치다. 여기서 사용한 faster-whisper word timestamps API는 토큰별 전체 빔 후보 순위와 logits를 제공하지 않는다. 따라서 본 실험은 SR-CEM 구현이나 성능 재현이 아니다.
- Huo et al., [Identifying and Calibrating Overconfidence in Noisy Speech Recognition](https://arxiv.org/abs/2509.07195), 2025-09-08, ASRU2025. 논문은 R-SPIN -18~-5dB의 선택적 토큰 온도 보정에서 ECE 58% 상대 감소를 보고한다. 본 연구는 잡음 데이터 없이 단어 확률과 길이만 관측하므로 해당 수치를 직접 비교하거나 선택적 token temperature라고 부르지 않는다.

## 실제 실험

MIT 공개 음성 데이터 danielrosehill/ASR-WPM-And-Background-Noise-Eval revision 8661332b248e58ac6c1e21e8e3e7da190a9692e2 중 기존 승인된 조용한 녹음 5개(속삭임 3, 일반 2), 스크립트 2개(technology, nature). https://huggingface.co/datasets/danielrosehill/ASR-WPM-And-Background-Noise-Eval 및 https://github.com/danielrosehill/Whisper-WPM-Eval revision 134868efa651e67549a3e073c879594808b43ee3. 모든 WAV·원본 스크립트·모델 파일 SHA256이 기존 명세와 일치했다. 공개 녹음 하나의 화자, 실제 녹음이며 스크립트 자체는 별도 정답 검수 없음. 음악/잡음 샘플·사용자 음성은 사용하지 않았다. 모델은 Systran/faster-whisper-base.en revision 3d3d5dee26484f91867d81cb899cfcf72b96be6c, faster-whisper 1.2.1, CTranslate2 4.9.5, tokenizers 0.21.4, CPU int8 2 threads.

두 스크립트 단위로 상호 홀드아웃: A 전체 단어를 보정에 사용하고 B 전체를 평가한 뒤 반대로 검증한다. 동일 스크립트·녹음의 단어 무작위 분할 없음. 독립 화자 검증은 아님. 일반 발화는 nature 그룹에만 속한다. 단위 편집거리로 참조 및 인식 단어를 정렬하고 누락/치환/삽입을 각각 센다. 누락 단어는 점수가 관측되지 않으므로 확률 보정 분모에서 제외하며 별도 집계한다. 원시 확률, 고정 L2 로지스틱(단어 확률 logit), 동일 모델에 고정 범위 log-duration 추가를 비교한다. 관측된 두 그룹으로 별도 테스트 튜닝 없음. 중간 결과 단어/음성은 저장하지 않는다.

| 방법 | Brier | ECE10 | ≥0.90 포함 / 오답 | ≥0.70 포함 / 오답 |
|---|---:|---:|---:|---:|
| 원시 확률 | .030597 | .030364 | 596 / 6 | 669 / 14 |
| 로지스틱 | .030654 | .016535 | 618 / 6 | 678 / 15 |
| 로지스틱+길이 | .029267 | .021351 | 628 / 6 | 680 / 15 |

717 인식 단어 중 오답 40 (삽입/치환), 별도 누락 2. 전체 출력의 확률 관측 누락 0. 속삭임 431개/31오답에서 Brier .039554→.039930→.038916, ECE .028682→.019302→.027614. 일반 발화 286개/9오답에서 Brier .017098→.016675→.014726. 0.90 이상 확신한 오답 개수는 보정 후 줄지 않았다. 따라서 낮아진 ECE만으로 자동 수정/확정의 정확성이 높아졌다고 결론 내리지 않는다. 0.70 이상은 오히려 오답 1개가 추가됨. ASR 단어 타임스탬프 활성화 시 이전 단순 텍스트 디코드와 결과가 달라질 수 있다. 이 데이터는 이미 다른 연구에서 사용된 공개 데이터이므로 완전히 새로운 최종 시험도 아니다.

디코딩 5.461~7.857s/clip, 보정 계산 자체 fold당 학습 3.755~22.306ms, 예측 0.152~0.227ms (호스트). Phone 실시간 지연이나 마이크 수음 지연 아님. 지금은 원시 점수와 보정 후보를 함께 보여주는 검토용에 한정하며, 실제 한국어·속삭임·잡음·독립 화자 단위로 새 분할/보정 후 검증해야 한다. 순위 정보 사용은 backend가 실제 빔 후보다중 정보를 제공할 경우 별도 검증한다.

실행: python test_evaluate.py (합성 숫자/문자 fixture와 집계 파일 검사 5/5, 음성 생성 없음); python evaluate.py --root AUTHORIZED_FIXTURE_DIRECTORY --model PINNED_MODEL_DIRECTORY --output report.json. report.json은 실제 실행 집계에 한하며 원문/인식 문장이나 오디오를 포함하지 않는다.

CI 자산 없는 검증: 해당 디렉터리에서 python test_evaluate.py. 저장소 루트에서 git ls-files experiments/whisper-domain/word-confidence 로 README.md, evaluate.py, report.json, test_evaluate.py 네 파일만 추적되는지 확인한다.
