# R2/R5 한국어 방송·시장 해설 받아쓰기 연구: 원천자료 검토

**상태: SOURCE_SURVEY_ONLY / 새 ASR 실행 0건.** 방송·YouTube·자연 금융 해설의 직접 시험은 원본 음성 활용 조건과 대응 참조를 동시에 확인하지 못하여 미실행. 현재 연구 기록의 기존 실측만 비교한다. 시험 실패나 인식률 0%를 의미하지 않는다. 새로운 CER/coverage/latency는 미측정(null).

## 원천 후보와 실제 접근 경계

| 출처 | 확인한 내용 | 결정 |
|---|---|---|
| [KTV 나누리 경제 브리핑](https://nanuri.ktv.go.kr/broad/policy/PG2260016D/detail?cntntsId=2088699), [질의응답](https://nanuri.ktv.go.kr/theme/02/detail?cntntsId=2103186) | 공공누리 제1유형, 경제 브리핑 및 자연 질의응답 후보. 시간별 녹취가 있으나 오기와 부정확한 표현이 보여 사람 검수 정답으로 인정하기 어려움. [원본 다운로드 경로](https://nanuri.ktv.go.kr/collection/contentCollectionDetail.do?cntntsId=2088773)는 로그인 필요. [자료 이용조건](https://nanuri.ktv.go.kr/theme/06/detail?cntntsId=2075347)은 원본 재배포, 승인 없는 자동 대량 수집, 제3자 권리 등을 별도 제한. | 사용자 승인·허가된 직접 음성 제공 및 음원 권리 확인 전 미실행. 자막은 검증 전 정답 아님. |
| [KDI 경제 보고서와 영상](https://www.kdi.re.kr/research/economy?pub_no=18120), [정책브리핑 저작권 안내](https://m.korea.kr/etc/copyRight.do?pWise=mSub&pWiseSub=copyRight) | 텍스트 공개 여부와 연결된 영상/음원의 권리가 동일하다고 볼 수 없음. | 공개문서만 보고 영상 추출 허가를 가정하지 않음. |
| [한국은행 저작권 정책](https://www.bok.or.kr/portal/main/contents.do?menuNo=200228) | 공공데이터 해당 여부 외에 별도 이용허가가 필요한 경우가 있음. | 경제 영상·음원의 개별 허가 미확인. |
| [MBC 뉴스](https://imnews.imbc.com/original/14f/5805751_29052.html), [연합뉴스](https://www.yna.co.kr/view/AKR20250713000100011) | 공식 페이지의 저작권 고지에서 무단 AI 활용을 제한함. | 원본 미다운로드. 김단테도 직접 파일·재이용 조건 미확인, 미시험. |
| [otoSpeech Korean 샘플](https://huggingface.co/datasets/otoearth/otospeech_korean_samples), [공식 API](https://huggingface.co/api/datasets/otoearth/otospeech_korean_samples) | 7개 실제 자연 대화, 공개 카드 CC BY4.0. API revision `d5bc96baf029225b7d2a9e3a26858f656369b758`에서 `gated=manual`, `private=false`. 참조 대본도 미확인. | 접근 신청/우회 없음, 원본 미다운로드. 참가자 프로필 미사용. |
| [KsponSpeech 원 논문](https://ksp.etri.re.kr/ksp/article/file/62525.pdf), [배포 카드](https://huggingface.co/datasets/jubang0219/KsponSpeech) | 약 969시간 실제 자연 대화와 이중 전사. 국내 사용자 제한, CC BY-NC-ND4.0 표시. | 제품 연구용 자동 사용·변형을 허가된 것으로 보지 않음. |
| [서울말 자연발화 코퍼스 OpenSLR113](https://www.openslr.org/113/), [TEDxKR OpenSLR58](https://www.openslr.org/58/) | 자연 발화 및 실제 한국어 발표; CC BY-NC2.0 및 BY-NC-ND4.0. | 상업 제품 연구·속도 편집 범위 미확인, 미사용. |
| [MagicHub 한국어 자연 대화](https://magichub.com/datasets/korean-conversational-speech-corpus/), [배포 조건](https://huggingface.co/datasets/MagicHub/korean-conversational-speech-corpus) | 실제 대화 5.22시간, 별도 로그인 및 연구용/저작권 제한. | 제품 개발 허가 미확인, 미사용. |

조선/중앙/동아는 후보에서 제외하였다. 공개 스트리밍 시청 가능 여부는 원본 다운로드·변형·연구 이용 권리의 증거가 아니다. 자료의 원본·자막·대본·사람 식별자 어느 것도 이 변경에 포함하지 않는다.

## 이미 수행된 측정 (새 실행 아님)

동일 계열 pinned Whisper base multilingual CPU int8, 한국어 고정 beam5 실험 중 아래 공개 녹음 기반 수치가 있다. 일반/뉴스 낭독 행은 각 자료 내부 원본과 1.5x 짝 비교이며, 서로 다른 자료를 사용했다. 실제 시장 해설, 방송 앵커 또는 자연 고속 발화에 대한 우열은 판단할 수 없다.

| 이미 공개된 연구 | 원본 strict CER | 1.5x strict CER |
|---|---:|---:|
| [FLEURS 일반 낭독 8건](../korean-ordinary-confidence/FAST-SPEED.md) | 50/401 = 12.47% | 65/401 = 16.21% |
| [Zeroth 뉴스 문장 낭독 8건](../news-read-pilot/README.md) | 31/274 = 11.31% | 54/274 = 19.71% |

[HiKE 한국어·영어 혼합 8건](../hike-mixed-pilot/README.md)은 706 문자 참조 길이에서 forced-KO greedy 404/706 및 auto greedy 189/706 CER; 언어 동등 음역 용어 types 11→13/19. 단일 긴 반복 오류 행의 영향이 커서 실제 금융 영어·종목명·수치 정확도나 기본 자동 언어 판정 우위로 해석할 수 없다. 수치/영문 앵커가 어느 실제 해설에서 정확했는지는 아직 측정하지 않았다.

## 허가된 원본이 확보된 뒤 고정 비교 계획

1. 서로 다른 실제 한국어 경제 브리핑/시장 대화에서 30–90초 2–4개를 ASR 결과 보기 전 시간 구간 고정. 원본 권리, 제3자 음원 없음, 음성과 동기화한 검수 참조 확인. 참조가 미확인일 때 CER·정답 coverage는 null, 자동자막과의 편집거리/출력간 일치만 분리 보고.
2. 기존 [faster-whisper base](https://huggingface.co/Systran/faster-whisper-base) revision `ebe41f70d5b6dfa9166e2c581c45c9c0cfc57b66`, CPU int8 4 threads, language ko, temperature0, VAD off, previous-text conditioning off, beam1/5. 기존 모델 및 입력 파일 hashes 고정. 정상 원본과 FFmpeg atempo 1.5x 짝 평가. 원본 발화속도 변화·YouTube 실제 처리와는 구별한다.
3. 참조 검증시 NFC/casefold 후 Unicode letters/numbers 기반 CER, 수치·영문 토큰의 정확한 표기와 참조 대비 개수/누락/오삽입 집계, 시간과 처리 RTF. 동일 입력 결과의 정규화 편집거리 일치는 정확도가 아니다. 화자 신원 추정, 실제 계좌 정보 수집 또는 시장 투자 판단은 연구 범위 밖.
4. 기록은 집계 및 source provenance만. 원본이나 전사·인식 문자열은 Git에 남기지 않는다. 휴대폰 상태·APK 배포·자동 반영과는 별개.
