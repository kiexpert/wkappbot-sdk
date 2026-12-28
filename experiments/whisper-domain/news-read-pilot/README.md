# R1/R2 한국어 뉴스 낭독 대조 — 사전등록

사용자 목표: 뉴스 앵커 수준의 발음에 가까운 읽기 음성에서 일반/빠른 받아쓰기 시험. 실제 앵커 음성 파일의 자유로운 접근/배포 허가는 확인되지 않았다. **앵커 검증을 하지 않고**, 뉴스 문장 낭독 자원으로 대체한다.

- [AIHub 뉴스 대본 및 앵커 음성 데이터 71557](https://aihub.or.kr/aihubdata/data/view.do?aihubDataSe=&currMenu=&dataSetSn=71557&topMenu=): 1,132시간, 발화자 86명, 381,456건, SBS/YTN/KBS/OBS/MBC 원천 기사; 현재/전직/준비생 아나운서. 공개 카탈로그는 국내 신청자 제한을 명시한다. 신청·로그인·별도 권한 없이 다운로드하지 않는다. 최적의 후속 후보이나 실제 사용권 확인 필요.
- [LDC Korean Broadcast News Speech](https://catalog.ldc.upenn.edu/LDC2006S42), [Transcripts](https://catalog.ldc.upenn.edu/LDC2006T14): 13시간 방송 뉴스, 별도 계약/권한. 무단 다운로드 없음.
- [KSS](https://huggingface.co/datasets/Bingsu/KSS_Dataset): 전문 성우 1명과 대본, CC BY-NC-SA 4.0, 상업 용도 금지. 제품 개발용 본 시험에 사용하지 않음.
- [Zeroth Korean OpenSLR40](https://openslr.org/40/), Lucas Jo & Wonkyum Lee, CC BY 4.0. 공식 자료 457 test utterances/10 corpus participants. [Interspeech kosp2e 논문](https://www.isca-archive.org/interspeech_2021/cho21b_interspeech.html) 및 [저자 저장소](https://github.com/warnikchow/kosp2e)에서 news/newspaper 문장 낭독 자료로 설명. 실제 방송 앵커, 표준 발음의 개별 확인, 방송 원본은 아니다.
- [국립국어원 표준 발음법](https://korean.go.kr/kornorms/regltn/regltnView.do?regltn_code=0002): 문맥/복수 허용 발음이 있으므로 단순 철자나 한 앵커의 소리가 유일한 정답이라는 가정 금지.

계획: 기존 승인된 Zeroth test parquet revision 1fe937899f828af822293d05e086200946088bdf, SHA 2f6382b902622ede1bf35e5a167a9b06b0f1b8c896e1947324b8b5180fca7502. 이전 120 익명 구분, 100 연속성, 8 버스,8 중첩,8 검토전환, 기간 관측의 고정 선택을 입력 그대로 재현하여 제외한다 (교집합 가능, 합집합 개수 보고). 새 seed 150823, 서로 다른 8 corpus groups에서 각각 2–12초 실제 기존 발화 1개, 중복 normalized reference/이전 정확한 음성 bytes hash 제외, ASR 결과를 보지 않고 선택. group 값/row ID는 메모리에서만 사용하고 결과에 기록하지 않는다. 이전 연구에서 같은 말뭉치를 사용했으므로 새 corpus 자체라고 주장하지 않는다.

두 속도 1x와 FFmpeg pitch-preserved 1.5x, 둘 다 same-source 짝 평가. Whisper base multilingual, 기존 FLEURS와 같은 정확한 공개 MIT 모델 revision ebe41f70d5b6dfa9166e2c581c45c9c0cfc57b66, CPU int8 4 threads, language ko, temp0, VAD off, word timestamps on, previous prompt off, beam1/5. 두 beam은 같은 모델. NFC casefold + Unicode L/N만 남긴 동일 엄격 CER, 숫자 발음 normalization 없음. 기존 FLEURS 일반/1.5x 수치와 문맥 비교만 수행; 서로 다른 입력이어서 성능 우위나 발음 표준화 판정 아님. 별도 학습·정답 재전사·튜닝 없음.

실행: Python NumPy 2.3.5 + PyArrow 25.0.1 selector, 기존 pinned faster-whisper/CT2/PyAV/NumPy venv worker. Model 파일 SHA 전수 검증, 로컬 파일만 사용. 기존 음원은 일시적으로 메모리/프로세스 파이프에만 전달한다. 코퍼스 보관 경로는 무시된 연구 자산, 결과 파일에 음원/대본/인식 문장/사람 식별자/row ID/voice embedding 없음. 보고는 ordinal/길이/오류 수/정규화 기준 길이/시간/원시 모델 점수 집계만.

`python test_evaluate.py`; `python evaluate.py --parquet <pinned-test.parquet> --model <pinned-model-dir> --worker-python <existing-venv-python> --output report.json`.

## 실제 결과 (MEASURED)

사전등록 `c8e366d`, 동일 조건의 모델 호출 결과를 전달하는 과정에서 native stdout 진단이 JSON에 섞여 첫 실행 집계 파싱 실패. `3cfde24`에서 결과 프레임만 분리하고 같은 선택/모델/설정으로 재실행했다. 원문이나 인식 텍스트는 기록하지 않았다.

공식 허가된 test parquet는 [고정 파일](https://huggingface.co/datasets/kresnik/zeroth_korean/resolve/1fe937899f828af822293d05e086200946088bdf/data/test-00000-of-00001.parquet)에서 SHA 일치 확인. 457개 중 이전 샘플 선정 코드에서 복원한 120+100+8+8+8+10개는 일부 교집합 포함하여 합집합 241개이며 실제 새 선택 8개와 행 중복 0. 기존 8명 corpus group 원본 식별값은 저장하지 않음. 같은 corpus임에도 이전 선택과 다른 녹음이다; 모델 학습에 포함되지 않았음을 보장할 수는 없다. 원본 길이 5.44–9.33s, 빠른 파생 3.62–6.21s. 정규화 참조 274문자. 실제 32번 모델 호출, 빈 결과 0개.

| 조건 | Zeroth 뉴스 문장 낭독 유사 자료 | FLEURS 일반 낭독 별도 자료 |
|---|---:|---:|
| 1x beam1 | 36/274 (13.14%) | 53/401 (13.22%) |
| 1x beam5 | 31/274 (11.31%) | 50/401 (12.47%) |
| 1.5x beam1 | 58/274 (21.17%) | 81/401 (20.20%) |
| 1.5x beam5 | 54/274 (19.71%) | 65/401 (16.21%) |

FLEURS 일반 [공식 기록](../korean-ordinary-confidence/README.md); 1.5x 별도 experiment aggregate SHA `1d3f0ef0b1977562067934ad879482629ed087d404ecef54fbb6a16baddf9b8f`. 유사한 모델 설정/정규화에도 서로 다른 녹음·참조·길이이므로 교차 코퍼스 상대 우위나 발음 품질을 의미하지 않는다.

새 Zeroth 패널에서 1.5x로 빨라지면 beam1 6개 악화/2개 동률/0개 개선, beam5 5개 악화/3개 동률/0개 개선. 정상 속도 beam5에서 유일한 완전 일치도 1.5x에서 5자 오류였다. 호스트 모델 decode 중앙값 1x beam1/5 0.965/1.227s, 1.5x 1.070/1.194s (FFmpeg 변환과 실제 폰 처리 지연 제외). 확률 점수는 보정된 정답 확률 아님. 정확한 결과 SHA `70716350b31d0110a5e1804510bbf7807c5c15d278a7892d37f0297af099ccfc`.

판단: 뉴스 문장 낭독 계열의 실제 한국어에도 빠른 재생 품질 저하가 존재한다. 정상 발화에서는 beam5 후보가 총 5자 오류를 줄였으나, 빠른 발화에서는 총 4자만 줄였고 개별 문장은 오히려 악화되기도 한다. 실제 방송 앵커의 표준 발음 지도, 개인 음색 학습, 인간 속삭임, 제품 설정 변경은 미검증. 허가된 전문 앵커 자료가 확보되면 독립 화자/출처를 나눈 실제 낭독과 자연 고속 발화로 평가하고, 표준 발음법의 문맥과 허용 변이를 별도 확인할 것. 현재 결과로 특정 사람의 발음 품질 순위를 매기거나 발음을 표준화했다고 주장하지 않는다.

자산 없는 CI 테스트는 고정 산술·집계·개인 데이터 없는 결과 스키마를 확인할 뿐 실제 ASR을 재실행하지 않는다.
