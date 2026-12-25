# 한국어 인간 발음 — 공개 메타데이터 후보 manifest

**METADATA_ONLY / 음원 다운로드 0 / 음향 학습·평가 0.** 기존 합성 사전의 사람 발음 holdout 5건(전체 synthetic bank top1/top5 0)은 source가 부족하다. [기존 정확한 보고서](../system-80-audit/report.json), SHA256 `c7f12cc9e2e4acba058f08cf60f9b424b2c07964211de23174ce49b97a1dcf8d`. 새 후보는 아직 실제 pronunciation/audio/reference 검증 전이며 성능 수치나 verified dictionary row로 세지 않는다.

## 실제 확인한 공개 메타데이터

[Wikimedia Commons Lingua Libre Korean](https://commons.wikimedia.org/wiki/Category:Lingua_Libre_pronunciation-kor)에는 1,024개 파일 표시. 6개 페이지 web metadata에서 노출된 868개 파일명 중 엄격한 NFC 단일 한글 완성형 표기는 87개 파일/85개 label 후보에 해당한다. 전체 파일의 완전한 집계가 아니라 관측된 하한이다. 이전 5개 라벨(강/구/문/잎/차) 및 같은 공개 recorder alias family를 보수적으로 제외하면 43개 후보(각 label1)에 대해 Commons [imageinfo API](https://www.mediawiki.org/wiki/API:Imageinfo/en) 및 revisions를 조회했다. 43 후보+5 기존 파일, 개별 record 48개, 각 요청 6개 이하. 파일 원본을 받지 않고 metadata만 조회.

- 39개 **CC0** 파일: 직접 공식 `upload.wikimedia.org` 원본 URL, MIME audio/wav, Commons SHA1, file revision, 한국어 `Q9176`, label 메타데이터 일치. 38건 file-description의 explicit transcription/languageId/speakerId, 1건 Commons Structured Data audio transcription P9533/언어 P407/CC0 P275 및 declared group P10894 qualifier. 직접 원본 링크는 API에 명시된 파일 주소이고 별도 HEAD/오디오 재생/다운로드를 하지 않았다. `waveform_sha256:null`, `pronunciation_verified:false`.
- 나머지 4개는 실제 파일 라이선스 **CC BY-SA4.0** (예: [남](https://commons.wikimedia.org/wiki/File:LL-Q9176_(kor)-HappyMidnight-%EB%82%A8.wav)), CC0 후보 manifest에서 제외. 프로젝트 이름이 같다고 전부 CC0으로 볼 수 없다. License URL도 공식 deed.en metadata로 검증.
- 기존 5개의 exact prior waveform SHA256와 현재 Commons SHA1을 `prior_exclusions`에 저장했다. 두 명시적 source-group IDs는 이전 recorder family에 포함되며 새 39개의 declared group과 충돌하지 않는다. 신규 39 SHA1 / 39 labels 중복0, prior label/SHA1 교집합0. 실제 파일 bytes의 SHA256 또는 발음은 아직 미검증. 공개 file URL은 provenance에 필요하지만 새로운 인물 신원 추정 없음.
- 새 후보의 declared recording groups는 **2개(38,1)**, 두 그룹에서 동일 label 반복0. 인원수 또는 실제 사람 독립성을 증명하지 못하며 human→human same-label train/holdout은 불가능. 39건은 메타데이터-qualified, 실제 학습/측정 자격0. 사람 voiceprint, 이름 분류, cross-session matching은 금지.

다음 단계: 소리 파일 사용 권한 확인 후 exact SHA1/actual SHA256 검증, prior SHA256 완전 중복 배제, 청취 또는 독립 검수로 음성만/라벨 일치/정상 발화 확인, 품질과 언어 조건 분리. 기존 synthetic bank는 동결한 상태에서 검증된 39 이하 실제 human clip으로 top1/top5 및 미확정/OOV/coverage를 평가; 후보 선택 결과와 검증 실패를 별도 보고. 사람이 말한 한 음절 철자는 음운 동일성 보증이 아니며 받침·연음·동음이의는 별도 정답 집합/abstention. 부족한 독립 label은 학습 데이터로 착각하지 않는다.

## 확대 가능한 참조 자료

1. [Zeroth Korean OpenSLR40](https://openslr.org/40/), CC BY4.0, 51.6h/22,263 train utterances/105 groups, 1.2h/457 test/10 groups; source group 기준 독립 split 유지. 텍스트 전사만 있고 gold phone timestamps 없음. [Korean MFA v3 acoustic model](https://mfa-models.readthedocs.io/en/latest/acoustic/Korean/Korean%20MFA%20acoustic%20model%20v3_0_0.html), [dictionary](https://mfa-models.readthedocs.io/en/latest/dictionary/Korean/Korean%20MFA%20dictionary%20v3_0_0.html), [G2P](https://mfa-models.readthedocs.io/en/latest/g2p/Korean/Korean%20MFA%20G2P%20model%20v3_0_0.html)은 각각 CC BY4.0. 고정 입력/모델/사전 SHA와 alignment version, word/phone boundary, context pronunciation을 기록하며 정답을 아는 수동 검수 표본에서 boundary error/label error를 별도 평가. 모델은 발음 품질을 판정하는 gold가 아니다. 자동 후보와 수동 검증 자료를 분리한다. 원본 허가와 모델 라이선스 확인 및 실제 검증 이후 별도 실험.
2. [Seoul Corpus OpenSLR113](https://openslr.org/113/)은 실제 phone boundaries와 40개 source groups, 수동 수정/분석 논문 있지만 CC BY-NC2.0, 제품 개발에서 별도 허가 없이는 사용하지 않는다. [K-University-AIED 단음절 726 recordings](https://huggingface.co/datasets/K-University-AIED/korean_monosyllabic_speech)는 CC BY-NC-ND4.0, 동일 제외. AIHub 발음 TextGrid/교육 데이터는 접근 및 이용 조건 확인 전 미사용.
3. [ASMR-WS 한국어 실제 속삭임 연구](https://www.frontiersin.org/journals/neuroscience/articles/10.3389/fnins.2023.1120311/full)에서 Korean 1h28min/4 여성 sources, CC BY 원본을 사용하고 두 검수자가 음악·잡음·다중화자 제외, 2/1/1 source split. 음성의 label은 언어뿐이며 음절/문장 gold 없음. 저자는 논문에서 자료 제공 가능하다고 명시하지만 직접 공개 다운로드 경로 확인 안 됨. 저자 제공 파일과 개별 저작권 및 독립 human transcription이 필요하고, 현재 연락/신청/YouTube 추출 하지 않았다. 합성 속삭임과 실제 한국어 속삭임을 구별한다.

`build_manifest.py`는 public API metadata capture를 오프라인에서 읽어 prior report hash, 고정 source inventories, strict label/license/url/SHA1을 검증한다. 원본 metadata dump에는 불필요한 작성자 설명이 포함될 수 있어 공개 artifact에 넣지 않는다. `manifest.json`은 필요한 공개 provenance만 보관하고 `python test_manifest.py`로 asset-free 계약 재검증. 실제 다운로드/모델 실행 코드 없음.
