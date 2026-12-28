# 잡음에 강한 속삭지문 후보 검색 — 실제 일반 발화 대조

실제 한국어 일반 낭독 Zeroth Korean [OpenSLR40](https://openslr.org/40/), CC BY4.0. 고정 [test parquet](https://huggingface.co/datasets/kresnik/zeroth_korean/resolve/1fe937899f828af822293d05e086200946088bdf/data/test-00000-of-00001.parquet), SHA256 2f6382b902622ede1bf35e5a167a9b06b0f1b8c896e1947324b8b5180fca7502. 동일 corpus에서 고정 seed로 익명 녹음 그룹 5/5 분리, 동일 정답 문장 16종 각 clean reference 1개와 다른 녹음 query 1개. 고정 5 개발/11 검증 문장; reference bank 16종의 분류 대조, 실제 사람 속삭임이나 음절/자소 검색·ASR 정확도 시험은 아니다. 화자 이름과 ID, 음원, 문장 원문, 임베딩은 출력에 없다. 기존 Zeroth 연구에 사용된 자료와 완전 독립 출처라는 주장도 아니다.

독립 seed의 AR(1) 유색·충격 절차 잡음, +10/0/-5dB 및 잡음만 대조. 40 mel ×48 정규화 시간 bins. Baseline full log-mel cosine DTW, partial PCEN 적응형 대역 에너지 압축 및 거리 cap/가중·경계 부분 일치 DTW, 320비트 coarse 그룹 Hamming top8+경계 동률 shortlist 후 동일 재평가. PCEN과 부분 cost를 동시에 변경했으므로 개별 공헌을 분리하지 못했다. 검토 gate는 개발 5개만으로 min_margin=max(.02,max noise-only dev gap+1e-6), max_cost=median correct dev top1 cost. 최종 후보 확정 아님. 검증에서는 기준을 재조정하지 않는다.

실행: Python NumPy 2.3.5, SciPy 1.17.0, PyArrow25.0.1, FFmpeg. 실제 음성을 별도 승인 경로에서 읽으며 파형/원문/식별값을 저장하지 않는다.
```sh
OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=1 python evaluate.py /path/to/pinned/test.parquet > reproduced-report.json
python test_report.py
```

검증 11종에서 보수적인 동률 포함 guaranteed top1/top5:

| 조건 | log-mel full DTW | PCEN partial full | Hamming shortlist + partial |
|---|---:|---:|---:|
| clean | 4/6 | 3/8 | 3/8 |
| +10dB | 5/7 | 2/8 | 1/5 |
| 0dB | 1/7 | 0/6 | 0/7 |
| -5dB | 1/3 | 2/6 | 1/4 |

noise-only 11개에서 세 방식 모두 gate 통과0. 잡음 속 실제 정답도 전부 gate 통과0; 보수적이지만 실용적인 자동 확정은 아니다. clean baseline만 검토3/11(모두 정답). 후보 검색 상위5가 개선되는 조건이 있으나 top1 및 0dB 안정적 개선 없음. Shortlist는 -5dB에서 정답 포함 자체가 6/11뿐, 속도만으로는 선택 근거가 못 된다. 재실행은 agent 원본에서 경로 인자만 바꾼 정확한 코드; 모든 gate 값과 표의 수치 일치, host 시간은 별도 실행이라 다름. 루트 재실행 report SHA256 `6f19065fe85b333a1754df973d70feda2ecca6eb14552e385f939e264b9d9cc8`.

관련 1차 연구 (이 구현은 일부 아이디어만 비교했으며 논문 알고리즘 전체 재현 아님):
- [Wang et al., ICASSP 2017, trainable PCEN front-end](https://research.google/pubs/trainable-frontend-for-robust-and-far-field-keyword-spotting/): 적응형 대역 정규화와 압축.
- [Leung et al., Interspeech 2016](https://www.isca-archive.org/interspeech_2016/leung16_interspeech.html): 잡음/잔향 조건 부분 음향 검색.
- [Madhavi & Patil, Computer Speech & Language 2017](https://doi.org/10.1016/j.csl.2017.03.004): 부분 multi-path DTW 후보 검색.
- [Saxena et al., Interspeech 2015](https://www.isca-archive.org/interspeech_2015/saxena15_interspeech.html): 변별 특징 posteriorgram.
- [Oishi et al., Interspeech 2016](https://www.isca-archive.org/interspeech_2016/oishi16_interspeech.html): 후보 음향 DTW 재평가.
- [Denoising Data2Vec KWS 2024](https://arxiv.org/abs/2403.18560): 학습된 잡음 강건 특징, 본 연구 미학습.

다음 독립 검증: 실제 허용된 속삭임·음절/문장 분리 단위, 별도 잡음 출처, PCEN 단독과 partial 단독 ablation, 실제 phone end-to-end. 단일 기준 자동 억제·확정·사용자 음향 학습은 하지 않는다.
