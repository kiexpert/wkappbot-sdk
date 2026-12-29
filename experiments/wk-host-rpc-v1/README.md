# wk_host/1 — 단일 불변 JSONL RPC 경계 (ABI 무관)

`wk_host/1`은 모든 능력 호출을 **한 가지 모양의 JSONL RPC 프레임**으로 통일하는 경계다.
WASM 선형 메모리 ABI에 묶여 있던 `wk_host/0`(#1534)과 달리, **버전·권한 협상(`hello`/`negotiate`) + 모르는 필드 무시 + 단일 감사 JSONL**만 고정한다.
사양 전문은 [`SPEC.md`](./SPEC.md)에 있다.

- 기존 앱 동작 변경 **0** — `experiments/wk-host-rpc-v1/` 순수 추가 + 계약 테스트.
- 외부 의존 **0**, **Node 24** 호환 ESM. `.wasm` 바이너리 커밋 **0**.
- 요청 프레임: `{"v":1,"id":...,"cap":...,"op":...,"args":{...}}`
- 응답 프레임: `{"v":1,"id":...,"ok":bool,"result":...,"err":...}`

## 파일

| 파일 | 내용 |
|---|---|
| `SPEC.md` | v1 불변 사양 — 프레임, 핸드셰이크(버전·권한 협상), 6대 프리미티브(`exec`, `http.fetch`, `vault.inject`, `fs.kv`, `speak`, `ui.render`), 에러 코드, 감사 JSONL, 한계 |
| `wk_host_rpc.mjs` | 레퍼런스 구현(외부 의존 0): `negotiate`, `dispatch`, 미지 필드 무시, 미선언/거부 cap 차단(기본 DENY), 금고 주입 이스케이프, `http.fetch`(`#1534` `validateUrl`·`domainAllowed` 재사용), `fs.kv`, 단일 감사 기록 지점 |
| `compat_wk_host_0.mjs` | `#1534` `wk_host/0` `http.fetch` 요청 JSON 모양 → v1 프레임 → 레거시 `fetchCapability` 결과 모양 호환 어댑터 1건 |
| `test_wk_host_rpc.mjs` | Node 24 계약 테스트 **213 체크**. 모의 HTTP 서버 포함, 비밀값은 런타임 생성(파일 내 리터럴 0) |

## 검증

```sh
node test_wk_host_rpc.mjs
# -> {"suite":"wk_host_rpc","node":"v24.24.0","v8":"13.6.233.17-node.66","pass":213,"fail":0,"failures":[],...}
```

- 검증 환경: Node **v24.24.0** (V8 13.6.233.17-node.66).
- `bash scripts/public-safety-scan.sh experiments/wk-host-rpc-v1` → `PUBLIC-SAFETY HITS 0`
- `python3 scripts/private-name-check.py experiments/wk-host-rpc-v1 --owner kiexpert --hash 754961bb6a5574dd` → `files=4 hits=0`
- `.wasm` 파일 0개(애초에 이 경계는 ABI 무관 순수 JS).

## 계약 테스트 범위 (요약)

| 절 | 내용 |
|---|---|
| 0 | ABI 표면: 6대 프리미티브·op, 프로토콜 버전 1, 요청/응답/감사 필드 순서, 모듈 export |
| 1 | **`v1` 협상**: `hello`/`negotiate`, `supported_versions`·`declared_caps`·`granted_caps`·`refused_caps`·`ops`, 미래 `v:2` 봉투의 `[2,1]` 다운 협상, `v2` 전용 거부(`ERR_UNSUPPORTED_VERSION`), 미지 필드 무시 |
| 2 | 프레임 검증: 파싱 실패·배열·`id` 누락·`cap` 문자·`args` 배열·`v:0`·줄 상한·매 호출 감사 1줄 |
| 3 | 버전 고정: 협상 후 `v:2` 프레임 `ERR_VERSION` + 봉투·`args`·중첩 미지 필드 무시(에러 0) |
| 4 | **미선언/거부 `cap` 차단**: `ERR_CAP_DENIED`, 모르는 `cap`/`op` → `ERR_UNSUPPORTED_CAP`(크래시 0), 재협상 축소, 실패한 재협상 fail-closed |
| 5 | 6대 프리미티브: `exec.run`/`speak.say`/`ui.render.render` 핸들러, `fs.kv` CRUD·상한, `ERR_UNAVAILABLE`, 핸들러 오류 매핑(메시지 은닉) |
| 6 | **`vault` 비밀값 미노출 + 주입 이스케이프**: 응답/감사 비밀값 0, 헤더 CRLF·콜론·별칭 CRLF/경로 조작 거부, 위험 비밀값(CRLF·공백·비ASCII) 거부, 미허가 cap 차단 |
| 7 | `http.fetch`: 허용 도메인 GET + 금고 주입(게스트 `value`/`headers` 무시), 익명/HEAD/404, 도메인·스킴·IP·포트·자격증명·POST·본문·URL 거부(요청 0), 리다이렉트 허용 홉·evil 탈출·루프·Location 없음·303, 타임아웃·응답 상한, 금고 미허가 차단 |
| 8 | **감사 `seq` 단조**: 필드 순서·1..N 연속·decision/err 일관성·인자 값 0·파일 append-only + 재오픈 seq 이어짐 + 단일 기록 지점 정적 검사 |
| 9 | **`#1534` 호환 어댑터**: 레거시 요청 JSON → v1 → 레거시 결과 모양, 자동 핸드셰이크, 도메인/메서드 거부 코드, 404 허용, 비밀값 0 |
| 10 | **레드팀 회귀(F-02)**: vault 시크릿 `allowed_domains` 바인딩(정확·와일드카드 1라벨·잘못된 정책), 크로스오리진 리다이렉트 자동 박리, 비밀값 0 |

## 한계

- 레퍼런스 프로토타입이며 앱 런타임(안드로이드)은 아직 이 경계를 호출하지 않는다.
- `exec.run`·`speak.say`·`ui.render.render`는 호스트가 주입하는 핸들러로만 동작한다. `http.fetch`·`vault.inject`·`fs.kv`는 호스트 내장 구현이 있다.
- `fs.kv`는 세션 메모리(디스크 영속화 없음), 감사 파일 잠금·회전은 범위 밖이다.
- `http.fetch` DNS 재바인딩 방어는 `#1534`와 같은 수준(허용목록 정확 일치 + IP 리터럴 거부)이다.

추적: #1432 · 선행: #1534
