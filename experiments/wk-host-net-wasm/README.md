# wk_host/0 Phase 1 — `http.fetch` + `vault` 브리지 + GitHub WASM 게스트

`wk_host/0` 설계 사양서(2026-12-29)의 **Phase 1 최소 실동작 프로토타입**이다.
능력 호스트가 게스트 `.wasm`을 대신해 **허용 도메인(`api.github.com`)에서만** HTTPS GET/HEAD를 수행하고,
**금고 토큰은 게스트 선형 메모리로 절대 내보내지 않은 채** 호스트 쪽에서만 `Authorization: Bearer …` 헤더에 주입한다.
모든 능력 호출은 `host.dispatch()` **한 곳**에서 감사 JSONL로 남는다.

- 기존 앱 동작 변경 **0** — `experiments/wk-host-net-wasm/` 순수 추가 + 계약 테스트. 앱 런타임은 아직 게스트를 호출하지 않는다.
- 바이너리 `.wasm`은 커밋하지 않는다(`*.wasm` gitignore 유지). 핀은 `manifest.json`의 sha256.
- 게스트 import는 **`wk_host.host_fetch` 1개뿐** — clock·fs·socket·env·vault 접근 없음.

## 파일

| 파일 | 내용 |
|---|---|
| `github_info_guest.cpp` | 순수 게스트(freestanding C++, 힙 할당 0). `GET /repos/{owner}/{repo}` 요청 → JSON에서 `full_name`·`stargazers_count`·`default_branch`만 파싱 |
| `build.sh` | 재현 빌드: `zig c++ -std=c++20 -Os -target wasm32-freestanding -nostdlib -fno-exceptions -fno-rtti -s …` (Zig 0.17.1) |
| `manifest.json` | `id: github_info`, `abi: wk-host/0`, `wasm.sha256` pin, `max_memory_mb: 4`, `http.fetch.domains: ["api.github.com"]`(GET/HEAD), `vault.keys: ["gh_token"]` |
| `wk_host_net.mjs` | Node 24 능력 호스트: 매니페스트·핀 검증, `http.fetch` 정책, `vault.inject`, `host.dispatch()` 단일 감사, `CapabilityHost` |
| `guest_worker.mjs` | `worker_threads` 워커: 게스트 인스턴스 + SAB 메일박스. `wk_host.host_fetch`는 `Atomics.wait`로 메인 스레드의 비동기 fetch 결과를 받아 게스트 메모리로 복사 |
| `test.mjs` | Node 24 계약 테스트 **250 체크** (mock HTTP 서버) + `--real owner/repo` 실측 옵션 |

## ABI (`wk_host/0`, v0 — Phase 1)

- **guest import 1개**: `wk_host.host_fetch(req_ptr, req_len, out_ptr, out_cap) -> i32`
- **guest export 8개**: `memory`, `wk_abi_version`(0), `wk_inbuf`, `wk_inbuf_cap`(1024), `wk_outbuf`, `wk_outbuf_cap`(65600), `wk_repo_info(ownerPtr, ownerLen, repoPtr, repoLen, useVault)`, `wk_fetch_raw(reqLen)`
- **요청**(게스트 → 호스트, UTF-8 JSON ≤ 1024 B, 앞 3필드 외 키는 거부):
  `{"method":"GET","url":"https://api.github.com/repos/<owner>/<repo>","vault":[{"handle":"gh_token","header":"Authorization"}]}` (`body`는 읽기 전용 메서드에서 금지)
- **응답**(호스트 → 게스트 `out_ptr`): `[status:u32 LE][body_len:u32 LE][body bytes…]` — 반환값 `8 + body_len`, 오류는 음수 코드
- **오류 코드**: `EPERM -1`, `ENOTINMANIFEST -2`, `EINVAL -3`, `EDEADLINE -4`, `ENOSPC -5`, `EBADRESP -6`, `EAGAIN -7` (network failure)
- `wk_repo_info`는 2xx 응답에서 위 3필드를 뽑아 `{"full_name":..,"stargazers_count":N,"default_branch":..}`를 `wk_outbuf`에 쓴다(비2xx·필드 누락·파싱 실패 = `EBADRESP`). `useVault=0`이면 익명 공개 조회.
- `wk_fetch_raw`는 계약 테스트용 **적대적 게스트 경로**: 임의 요청 JSON을 그대로 `host_fetch`로 넘겨, 모든 정책이 게스트가 아니라 **호스트에서** 강제됨을 증명한다.

## 호스트 보안 불변식 (기본 DENY)

**매니페스트·핀 (로드 거부, 감사 `manifest/load` deny)**
- `abi == "wk-host/0"`, `id` 필수, `wasm.sha256` 64-hex 필수·**컴파일 전 대조**(불일치 = `wasm_sha256_mismatch`).
- import가 `wk_host.host_fetch` 하나뿐이 아니면 `wasm_unknown_import`, 필수 export 누락은 `wasm_export_missing`.
- `capabilities["http.fetch"].domains`가 없거나 비어 있으면 `cap_http_not_in_manifest` — **도메인 미선언 = 즉시 거부**.
- `http.fetch.methods`에 GET/HEAD 외(POST 등)가 있으면 `manifest_method_not_readonly`.
- 게스트 초기 메모리가 `max_memory_mb`(4 MiB)를 넘거나 실행 중 그 상한을 넘으면 호출 거부.

**`http.fetch`**
- HTTPS만, 호스트 이름 허용목록은 **정확 일치** 또는 `*.suffix`(딱 1단계 라벨만; bare suffix 불가). IP 리터럴(v4/v6), 포트≠443, URL 내 자격증명 거부. `redirect: "manual"`로 홉마다 `Location` 재검증, 최대 3홉(`redirect_*` 사유 코드), 타임아웃(단일 deadline), 응답 본문 상한(기본 64 KiB, 초과 시 `response_too_large`).
- `GET`/`HEAD` 읽기 전용만. `body` 금지, 게스트가 임의 헤더를 넣는 필드 자체가 없다(미지 필드 = `request_field_unknown`).
- 요청/응답 크기 상한: 요청 1 KiB, 응답 64 KiB(호스트) / 64 KiB+8 B(게스트 out 버퍼) / SAB 256 KiB.

**`vault.inject(handle, headerName)`**
- `handle`은 매니페스트 `vault.keys` 별칭만(`vault_key_not_in_manifest`), capability 미선언 시 `vault_not_in_manifest`, 비밀값 부재 시 `vault_secret_unavailable`.
- `headerName`은 Phase 1에서 `Authorization`만(`vault_header_denied`), 값은 호스트가 `Bearer <secret>`로 만들어 그 자리에서 `Headers`에 넣는다.
- 반환 객체는 `{ok, header}`뿐이고 비밀값은 **비열거 Symbol** 슬롯에만 둔다 → `JSON.stringify`/spread/`Object.values`에 0.
- 도메인 검증이 vault 해석보다 먼저 — 비허용 도메인 요청에서는 금고를 아예 건드리지 않는다.
- 감사에는 별칭(`gh_token`)만. **비밀값·`Bearer` 문자열·응답 본문·헤더 값은 감사 로그에 0.**

**`host.dispatch()` 단일 감사**
- 모든 능력 호출이 `dispatch()`를 지나 append-only JSONL 한 줄을 남긴다:
  `{seq, ts, module, sha256, session, cap, op, target, domain, status, decision, err, bytes, ms}`
- `seq`는 단조 증가(파일 재오픈 시 마지막 seq 이어서 증가). 감사 파일 append는 이 한 곳에서만 호출(소스 정적 검사 포함).

**격리**
- 게스트는 `worker_threads` 워커에서 돌고, import 브리지는 SAB 메일박스로 `Atomics.wait` → 메인 스레드는 `fetch` 동안 블로킹되지 않는다(테스트로 확인).
- `memory.buffer` 범위는 브리지 진입 시마다 검증(오버런 = `EINVAL`, 호스트 도달 전 차단).

## 빌드 · 검증

```sh
ZIG=/path/to/zig ./build.sh
# -> github_info_guest.wasm 4,597 bytes
# -> sha256 08db02f9daa3ce5630cdc22b315ca75b622428ee8593fd610e5dffecfb5a076c  (재빌드 동일)

node test.mjs
# -> {"wasm":"github_info_guest.wasm","bytes":4597,"sha256":"08db02f9…076c",
#     "node":"v24.24.0","v8":"13.6.233.17-node.66","pass":250,"fail":0,…}

node test.mjs --real octocat/Hello-World
# -> 실측: 공개 API 익명 GET 200, full_name "octocat/Hello-World",
#    stargazers_count 4391, default_branch "master" (pass 254, fail 0)
#    유효 토큰을 금고 값으로 쓰려면 WKHOST_REAL_TOKEN=<token> 환경변수 지정 시 vault 주입 경로로 호출
```

- 검증 환경: Zig **0.17.1**, Node **v24.24.0** (V8 13.6.233.17-node.66).
- `zig`가 없는 환경(CI 스크립트 셀프테스트 등)에서 `build.sh`는 빌드를 건너뛰고 exit 0.
- `WebAssembly.Module.imports` = `[wk_host.host_fetch]` **1개**, `WebAssembly.validate` = true, export 8개.
- `--real`은 선택 실행이며 기본 `node test.mjs`는 mock HTTP 서버만 사용한다.

### 계약 테스트 범위 (250 체크)

| 절 | 내용 |
|---|---|
| 0 | ABI·매니페스트: wasm validate, import 1개, export 8개, sha256 pin 일치, 도메인/메서드/vault 키 선언 |
| 1 | **정상 경로**: `api.github.com` GET + `vault` 주입 → mock 서버가 `Authorization: Bearer <secret>` 수신, `full_name`/`stargazers_count`/`default_branch` 파싱(중첩 가짜 필드 무시), **게스트 선형메모리에 비밀값 바이트 0·`Bearer ` 0**, 감사에 비밀값·헤더값·응답 본문 0, 감사 파일 append-only(seq 1…6 이어짐) |
| 2 | **매니페스트 기본 DENY**: sha 불일치, id 누락, sha pin 누락, abi 불일치, `http.fetch` 미선언, 도메인 빈 배열, 쓰기 메서드 선언, vault 키 미선언/미선언 capability/비밀값 부재 → 모두 거부 + 감사 deny + 네트워크 시도 0 |
| 3 | **도메인 허용목록**(적대적 게스트 `wk_fetch_raw`): evil.example, 접미/접두/서브도메인/후행점 트릭, http/ftp, 자격증명, 포트 8443/80, IPv4/IPv6, 잘못된 URL → 전부 거부·감사 domain 기록·fetch 시도 0. 대소문자 허용, 와일드카드 1단계만, **메인 스레드 비블로킹** 확인 |
| 4 | **메서드**: POST/DELETE/PUT/PATCH 거부, GET+body 거부, 미지 필드(`headers`) 거부, 잘못된 JSON 거부, 소문자 get 허용, HEAD 허용(본문 0), 404 → 게스트 `EBADRESP`·감사 status 404 |
| 5 | **리다이렉트**: 허용 hops 추적 + 각 hop vault 헤더 재적용, evil 도메인으로의 탈출 차단(`redirect_domain_denied`·evil은 fetch조차 안 함), 자격증명/http/IP 리다이렉트 거부, 루프 상한(4회째 거부), Location 없음, 303 → GET 전환 |
| 6 | **상한·경계**: 타임아웃(`EDEADLINE`, 1.5 s 내), 응답 상한 초과(`response_too_large`), 정확히 상한인 응답 허용, OOB ptr/len 3종 `EINVAL`, 게스트 인자 검증(슬래시·`..`·빈 값·초과 길이 등 7종) |
| 7 | **금고 불변식**: `vaultInject` 반환 객체의 `JSON.stringify`/spread 비밀값 0(Symbol 1개), 잘못된 handle/header, 게스트의 잘못된 header·handle·2중 주입 거부, 비허용 도메인에서는 vault 미실행, JS 수준 `fetchCapability` 동일 파이프라인, 전체 호출 후에도 게스트 메모리 비밀값 0 |
| 8 | **감사 위생·단일 지점**: 모든 줄 필수 필드·seq 1..N·decision 일관성, 비밀값/`Bearer`/본문 마커 0, `this.#record(` 호출 1곳=dispatch 내부(정적 검사), `appendFileSync` 1곳 |
| 9 | **실측 옵션**(`--real`): 실제 `api.github.com` 호출(무토큰 익명, 토큰 지정 시 vault 주입 경로) + 비밀값 메모리 0 검증 |

## 정직한 한계

- **프로토타입**이다: 앱 런타임(안드로이드)은 아직 이 호스트를 호출하지 않고, 로컬 Node 24에서만 실행·검증했다. Node `--permission` 아래에서는 `worker_threads`용 `--allow-worker`(#1514)가 필요하다.
- DNS 재바인딩 방어는 허용목록 정확 일치 + IP 리터럴 거부 수준이다. 고정 도메인 resolver 검증은 Phase 2에서 다룬다.
- `vault`는 Phase 1에서 별칭 1개·`Authorization` 헤더 1종만 지원한다. 다른 서비스의 헤더/쿼리 플레이스홀더 주입은 매니페스트 정책 확장이 필요하다.
- `--real` 실측은 공개 저장소 익명 조회 기준이다(유효 토큰이 있으면 `WKHOST_REAL_TOKEN`으로 금고 주입 경로를 실행).
- WASM은 커널 샌드박스가 아니다. 호스트 프로세스의 `wk_node_args`·`wkguard.c`·`wkfs.c`·`McpActionGate`는 그대로 유지하는 심층 방어 전제다.
- WASI preview1 shim·`fs`/`audio`/`ipc` 능력은 이 PR 범위 밖(Phase 1의 `http.fetch`+`vault`만).

추적: #1432
