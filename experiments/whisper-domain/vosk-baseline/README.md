# 독립 오프라인 Vosk 영어 비교 기준선

- [Vosk 공식 모델 목록](https://alphacephei.com/vosk/models): vosk-model-small-en-us-0.15, Apache-2.0, 휴대기기용 경량 모델. [공식 API](https://github.com/alphacep/vosk-api), [COPYING](https://github.com/alphacep/vosk-api/blob/master/COPYING) Apache-2.0. 공식 모델 [ZIP](https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip) SHA256 30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498. 실제 Vosk0.3.45 Python 및 native 파일 해시 고정; 모델 41,205,931B 압축/70,898,967B 확장, 이전 고정 base.en 4개 모델 파일 합 147,769,510B. APK 용량이나 메모리에 대한 수치가 아니다.
- #1253과 동일한 공개 비음악 음원 24개, 동일 정규화/정답 스크립트/편집 거리. hey-lemon CC BY4.0(속삭임8, 일반1, author-generated 비음성10)과 Daniel MIT(속삭임3, 일반2). 각 코퍼스 한 화자, 기존 자료 재사용. 원본 SHA256과 기준 보고서 SHA 고정; raw base.en 수치는 해당 실제 호스트 실행에서 그대로 읽었고 재인식하지 않았다. Vosk는 오프라인 16kHz, 4000샘플 단위, 시간 기다림 없이 입력. 실행이 7개 이후 끊겨 실제 집계 체크포인트 유지, 나머지 17개를 계약·해시 확인 후 재개. 어떤 음성/전사/화자 ID도 저장하지 않는다.

| 조건 | 비교 단어 | base.en 원시 오류 | Vosk 오류 | Vosk/base 오류수 |
|---|---:|---:|---:|---:|
| hey 속삭임 | 931 | 263 (28.25%) | 608 (65.31%) | 2.31 |
| Daniel 속삭임 | 418 | 72 (17.22%) | 86 (20.57%) | 1.19 |
| hey 일반 | 141 | 5 | 14 | 2.80 |
| Daniel 일반 | 284 | 10 | 23 | 2.30 |
| hey 비음성 | 0 | 삽입103 | 삽입4 | WER 정의 불가 |

속삭임 11개 두 엔진 모두 완전 빈 결과는 0; Vosk의 비음성 양성 4/10 vs base8/10, 반면 하나의 Daniel 속삭임에서는 base61 vs Vosk27 오류. 따라서 고정 한 엔진을 승자로 주장하지 않고 후보 증거 연구로 사용한다. Hey 속삭임 호스트 Vosk109.32s/기존 base30.05s, Daniel 속삭임27.06/9.75s; 호스트·세션·엔진 최적화 조건이 다르며 통제된 동일 기기 속도 비교나 Fold5 지연이 아니다. 별도의 실험 모델이며 실제 우리 앱 최적화 효과, 한국어, 다른 상용 경쟁 앱, 9배 우위를 주장하지 않는다. 현재 제품에서 모델을 내려받거나 자동 확정/라우팅하지 않는다.

실행: `python test_evaluate.py` (3 asset-free tests), `python evaluate.py --root AUTHORIZED_FIXTURE_DIR --inventory ../repeat-validation-fixtures.json --archive PINNED_VOSK_ZIP --base-report ../vad-review/report.json --checkpoint PRIVATE_CHECKPOINT --output report.json`. Report SHA256 9b65ca9c9c29f1055c869391e5c5c442d91b0632b8c5546d793eef33e3d31a11. 체크포인트는 정확한 코드/fixture/model 계약·숫자 집계·허용 필드 검증 후 재개하는 신뢰된 로컬 파일이지 서명 데이터가 아니다.
