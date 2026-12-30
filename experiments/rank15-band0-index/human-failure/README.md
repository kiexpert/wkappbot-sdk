# 실제 한국어 고립 발음 0/75의 원인 분리 (후속 진단)

#1690 reviewer 질문: 합성 음성에서는 B2가 개선되는데 실제 사람에서는 왜 0점인가?
**실제 사람이 읽은 CC0 소스 표시 발음** 25개/24철자, 1/1.5/3× 75관측을 이전
시험의 동일 PCM으로 재생성. 별도 검증자가 음소를 판정한 gold가 아니며 진짜 속삭임도
아니다. 기존 평가를 본 뒤 시행한 원인 분리 실험이므로 신규 독립 검증이나 모델 선택이 아님.

## 실제 통제 결과
- 기존 75 PCM SHA/Rank15 코드 정확 재생성, 원래 #1690 bounded search 결과/overflow
  300/300 일치. 실제 입력 변환/포트 변경 또는 채점 구현 오류라는 설명은 이 증거와 맞지
  않는다.
- official immutable 114575 pool SHA256 f8489...ecfc의 동일 3256 라벨 1× 정상 gallery,
  원래 APK WK15CAN2 619라벨/4770관측 SHA256 ab14...a1ff. 현재 정답 철자 존재는
  official 63/75(21녹음/20철자), APK 21/75(7철자).
- 고정 quiet-edge crop: 20ms RMS window, 10ms hop, 자기 peak RMS −20dB 이상
  첫/마지막 window, 양끝 20ms 여유. 75/75 변경, 중앙 제거량3718 samples =232ms.
  Rank15 기존 포트 그대로, 프레임 재계산. 정답을 사용하여 crop하지 않았다.
- 모든 label에 24점 ±4 DTW를 계산한 exhaustive 대 기존 coarse 24/overflow cap40,
  cap96. 다른 알고리즘이 아니라 같은 frame cost·DTW·label min; 전체 후보 비교로
  shortlist 누락만 통제. 최대 5위 경계 동률 포함, 분모에서 overflow/OOV 제외 금지.

| 사람 75 전체 | true in coarse (coverage) | overflow40 | exhaustive top1/top5 |
|---|---:|---:|---:|
| official full8 raw | 0/63 | 2 | 0/0 |
| official B2 raw | 0/63 | 15 | 0/0 |
| official full8 trim | 1/63 | 3 | 0/0 |
| official B2 trim | 2/63 | 15 | 0/0 |
| APK full8 raw | 0/21 | 0 | 0/0 |
| APK B2 raw | 4/21 | 11 | 0/1 |
| APK full8 trim | 2/21 | 0 | 0/0 |
| APK B2 trim | 4/21 | 1 | 0/1 |

cap96 overflow는 모든 사람 조건에서 0. 하지만 top1은 모두0. 따라서 shortlist/
overflow 및 앞뒤 여백만으로 설명되지 않는다. Official 63 covered 인간 true
exhaustive rank 중앙값 full8 536/B2 1011; 같은 철자의 20개 합성 fast 통제는
각각 중앙값1/1, exhaustive top1 12/20→17/20, top5 17/20→19/20. 동일 official
합성 whisper 통제 20개는 exhaustive top1 0→1, top5 1→1(전체 합성 결과와 다른
좁은 철자 subset). 사람과 합성은 강한 reference/representation domain 차이가 있다.
원인이 실제 발음, 성도, 음성 모델, 음절 경계/분절, 순위 표현의 어느 조합인지까지
이 실험으로 확정할 수 없다.

참고로 정답 목록을 미리 좁힌 oracle-size 20 covered 철자 bank에서는 official human
raw exhaustive top1 full8 12/75와 B2 12/75이다(전체75 분모, 실제 미지 어휘
인식 아님). 단순 후보 수만 줄여도 백점이 되지 않는다. 
같은 철자 2개뿐인 강은 동일 contributor alias, 서로 다른 PCM/source SHA, ±10ms
정규 상관 최대0.290. 반대쪽 녹음을 reference로 두고 자기 녹음 제외시 6개
배속 query top1 5/6→4/6, top5 6/6 양쪽. 독립 화자 일반화 증거 아님.

## Reproduce
Run from the review directory with exact existing source modules in the repository.
Restore the 25 CC0 source WAVs from the adjacent human-ko receipt (`python ../human-ko/acquire.py --run`) and stage the pinned public bank.bin in human-ko locally. No further media required; stop on HTTP429. Use official immutable main_pool.sqlite as explicit argument.
`python -S diagnose.py` only prints help; `python diagnose.py --pool /path/to/main_pool.sqlite` validates enriched receipt hashes, then all 75 original PCM and rank hashes before the same experiment. Only the compact aggregate is tracked; full local diagnostic.json, raw WAVs and databases are not committed. NumPy/ffmpeg required on explicit run.
No production activation, no new verified hits/training.
