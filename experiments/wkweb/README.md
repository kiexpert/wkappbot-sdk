# wkweb — `a11y` 중심 · `CDP` 어댑터 (통합 인터페이스 `wkweb` / `web` 별칭)

**`a11y`(접근성 의미 모델)가 본체이고 웹(`CDP`)과 Android 앱(`AccessibilityNodeInfo`)은 둘 다 같은 `a11y` 정규 노드로 투영되는 어댑터다.**
호출자는 어느 백엔드인지 모른 채 **같은 5동사**(`open · find · click · fill · state`)를 `wk_host/1` JSONL 프레임으로 쓴다.
모든 `open`/`click`/`fill`은 하네스 게이트를 먼저 통과하고, stale ref·위험 스킴·민감 필드 평문은 어댑터 호출 전에 거부되며, 비밀값은 응답·감사에 `0 B`도 남지 않는다. (프로토 — 기존 앱 동작 변경 0)

## 라인업

| 이름 (별칭) | 계층 | 하는 일 | 형태 |
| --- | --- | --- | --- |
| `wkhush` | 입력 · 음성 | 온디바이스 속삭속기(받아쓰기) 엔진·CLI | `$HOME/bin/wkhush.wasm`, `exec wkhush` |
| `wkpkg` | 배포 · 관리 | `exec <name>`가 실행할 `.wasm` 원자적 설치·업데이트·롤백·검증 | Node 24 CLI (`wkpkg.mjs`) |
| `wkadb` | 기기 제어 (포커스리스) | 무선 ADB · Shizuku `shell` 채널의 정책·명령 계획·금융앱/포커스 가드 | WASM 게스트(`wkadb_policy.wasm`) + 호스트 어댑터 |
| **`wkweb` (`web`)** | **웹 · 앱 공통 `a11y`** | **`a11y` 정규 노드를 본체로 CDP 웹과 Android 앱을 같은 5동사(`open/find/click/fill/state`)로 해석·조작** | **Node 24 ESM 레퍼런스 (`wkweb.mjs`)** |

## 파일

| 파일 | 내용 |
| --- | --- |
| `SPEC.md` | 철학 다이어그램, 정규 `a11y` 노드 스키마, 백엔드 투영표, 어댑터 계약, 5동사 JSONL 계약·오류 코드, 하네스·vault·감사 경계, 앱봇 코어 통합 로드맵(3단계) |
| `wkweb.mjs` | 외부 의존 0 · Node 24 ESM: `normalizeA11yNode`, `projectCdpAxNode`, `projectAndroidNode`, `projectCdpAxTree`, `projectAndroidTree`, `projectCanonicalTree`, `validateAdapterContract`, `createWkwebHost` |
| `test_wkweb.mjs` | 계약 테스트 **51개 / 체크 405개** (CDP↔Android 의미 등가성, 5동사, 게이트 거부 시 어댑터 호출 0, stale ref, 비밀값 0 B, 위험 스킴, 감사 1줄/프레임, 어댑터 계약) |
| `README.md` | 이 문서 — 3줄 요약 + 라인업 · 파일 · 검증 |

## 검증

```sh
node experiments/wkweb/test_wkweb.mjs
# {"suite":"wkweb","node":"v24.24.0","v8":"13.6.233.17-node.66","tests":51,"passed":51,"failed":0,"checks":405,"failures":[]}

bash scripts/public-safety-scan.sh experiments/wkweb   # PUBLIC-SAFETY HITS 0
python3 scripts/private-name-check.py . --owner kiexpert --hash 754961bb6a5574dd   # hits=0
```

- 검증 환경: Node **v24.24.0** (V8 13.6.233.17-node.66), 외부 패키지 0.
- 비밀값은 테스트가 `node:crypto` `randomBytes`로 실행 시 생성한다(파일 내 비밀 리터럴 0).

## 계약 테스트 범위 (51 테스트 / 405 체크)

| 절 | 내용 |
| --- | --- |
| A (1–14) | 정규 노드 스키마·키 순서 / **CDP ↔ Android 노드·트리 의미 등가성**(버튼·텍스트박스·비밀번호·체크박스·비활성·heading·link·img·statictext, ref까지 동일) / 모르는 필드 무시 / 멱등 / 불가능한 action 위조 차단 / ignored 승격 / 순환·상한 / parentId 없는 CDP 트리 |
| B (1–9) | 5동사 정상 경로(`open`→`state`→`find`→`click`→`fill`) / `find` 텍스트·role·name·regex·limit·민감값 검색 제외 / **같은 호스트에 CDP 어댑터와 Android 어댑터를 꽂아 결과가 완전히 동일함을 증명** / 모르는 필드 무시 / `cap:"web"` 별칭 |
| C (1–2) | JSONL `handleLine` 왕복·응답 키 순서 / `ERR_PARSE`·`ERR_FRAME`·`ERR_VERSION`·`ERR_UNSUPPORTED_CAP`(scope cap/op) |
| D (1–6) | **게이트 선판정**: open/click/fill/state 거부 시 어댑터 호출 0·세대 불변·감사 deny·게이트 코드 전달 / 게이트 예외 fail-closed / 게이트 없으면 default DENY |
| E (1–6) | **stale ref** (`state`·클릭 후 이전 ref → `ERR_STALE_REF`, 어댑터 호출 0) / 모르는 ref / 스냅샷 전 거부 / `click`·`fill` 동사 허용 검사 / ref 세대 인코딩 |
| F (1–6) | **비밀값 경계**: 민감 필드 평문 거부(`ERR_SECRET_FORBIDDEN`) / `vault` 핸들 주입 → 어댑터는 비밀값 수신, 응답·감사·게이트 payload엔 `0 B` / vault 실패 / Map·객체 vault / 인자 조합 검증 / 어댑터 예외 메시지 은닉 |
| G (1–3) | `open` **위험 스킴 거부**(`javascript:`·`file:`·`data:`·`vbscript:`·`about:`·`blob:`·`chrome:`·`ftp:`·`mailto:`·스킴 누락) — 게이트·어댑터 도달 0 / 자격증명 URL 거부 / 제어문자·길이 / `http:` 허용 |
| H (1–2) | 감사 **1줄/프레임**, `seq 1..N`, 필드 순서 고정, decision/err 일관성 / 값·URL 쿼리·비밀값 감사 0 |
| I (1–2) | 어댑터 계약 검증 — **포커스 탈취 선언(`stealsFocus`)·사람 탭 공유(`tabIsolation:"shared"`)** 어댑터는 호스트 생성 거부 |
| J (1) | 상수 표면(프로토콜·5동사·필드 순서·role·action·오류 코드) |

## 3줄 요약

1. 본체는 `a11y` 정규 노드(`ref · role · name · state · actions · children`) 하나, 웹(CDP)과 앱(Android)은 그 노드로 투영되는 두 어댑터다.
2. 호출자는 `wk_host/1` JSONL 봉투로 5동사(`open · find · click · fill · state`, `cap:"wkweb"` 또는 `"web"`)만 쓴다 — 백엔드가 바뀌어도 결과가 같다.
3. 하네스 게이트 선판정 · stale ref 거부 · 위험 스킴 차단 · vault 전용 민감 입력 · 단일 감사 로그(비밀값 0 B)가 어댑터 앞을 지킨다.

추적: #1432 · 선행: #1551 (`wk_host/1`), #1556 (`exec gh` 하네스 경계)
