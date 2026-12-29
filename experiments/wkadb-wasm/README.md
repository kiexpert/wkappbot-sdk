# wkadb WASM 게스트 (`wkadb_policy.wasm`) — PR-A

`wkadb`의 정책·명령 계획·금융앱/포커스 가드·ADB 헤더 파싱을 **무-import `wasm32-freestanding` 게스트**로 옮긴 프로토타입이다.
이 PR은 **기존 앱 동작 변경 0** — 실험 폴더 순수 추가와 계약 테스트만 담는다(앱 런타임은 아직 게스트를 호출하지 않음).
설계 사양서 v0.2(2026-12-29, 폰 `agy` 교차 리뷰 1회 반영)의 PR-A 범위다.

- 게스트는 상태·권한·소켓이 없다(import 0, clock/fs/socket 없음). 기본 DENY, 순수 계산.
- 게스트는 **구조화된 의도(structured intent)**만 내고, 최종 판정·argv 조립·소켓 연결·감사는 호스트가 한다.
- 바이너리 `.wasm`은 커밋하지 않는다(`*.wasm` gitignore). 핀은 `manifest.json`의 sha256.

## 파일

| 파일 | 내용 |
|---|---|
| `wkadb_policy.cpp` | `WkadbPolicy.kt`(PR #1470/#1478) 1:1 이식 + 구조화 의도 + ADB 헤더 파서. op 18개, import 0 |
| `build.sh` | 재현 빌드: `zig c++ -std=c++20 -Os -target wasm32-freestanding -nostdlib -fno-exceptions -fno-rtti -s -Wl,--gc-sections -Wl,--no-entry ...` |
| `manifest.json` | `id: wkadb`, `version: 0.1.0`, `abi: wk-host/0`, `phase: 1`, `wasm.sha256` pin, `max_memory_mb: 4`, capability `adb.shell`(`uid: 2000`) 선언 |
| `host_adapter.mjs` | 호스트(얇은 Kotlin/Shizuku 어댑터) 불변식의 JS 모델 — `hostGateCreate/Launch/Input`, `hostBuildLaunchArgv`, `hostGateLoopback`, `HostAudit` |
| `test.mjs` | Node 24 계약 테스트 **266 체크**. `node test.mjs [wasm 경로]` → `test_report.json` 출력 |

## ABI (`wk_host/0`, v0)

- **export 12개**: `memory`, `wk_abi_version`, `wk_inbuf`, `wk_inbuf_cap`, `wk_outbuf`, `wk_outbuf_cap`, `wk_call`, `wk_forbidden_flags`(4630), `wk_base_flags`(11721), `wk_max_displays`(1), `wk_shell_uid`(2000), `wk_min_sdk`(33).
- **import 0개** — 호스트 바인딩 자체가 없다(기본 DENY). 호스트 호출이 필요해지면 `wk_host.dispatch(cap, op, ptr, len)` 1개만 추가한다.
- 요청은 UTF-8 `k=v\n` 목록(`wk_inbuf`, 8192 B), 응답은 UTF-8 JSON 한 줄(`wk_outbuf`, 16384 B).
- op 18개: `STATUS 1`, `CREATE_REQUEST 2`, `CREATE 3`, `LAUNCH 4`, `INPUT_ARGV 5`, `DISPLAY_FLAGS 6`, `IS_LOOPBACK 7`, `LOOPBACK_ENDPOINT 8`, `LOOKS_FINANCIAL 9`, `MAY_ENABLE 10`, `MAY_DISABLE 11`, `STATE 12`, `LAUNCH_AFTER_FOCUS 13`, `REBOOT_STATUS 14`, `BOOT_CHANGED 15`, `ADB_HEADER 16`, `PHONE_FOCUS_STOLEN 17`, `RESOLVE_LAUNCH_DISPLAY 18`.

## 빌드 · 검증

```sh
ZIG=/path/to/zig ./build.sh
# -> wkadb_policy.wasm 25,905 bytes
# -> sha256 51c1ad764a25c1790c7f1b302cc48c76ca661dd7e88bee7a52bf6df2f9d0959d

node test.mjs wkadb_policy.wasm
# -> {"pass":266,"fail":0,...}   (Node v24.24.0 / V8 13.6.233.17-node.66, 2026-12-29)
```

- 검증 환경: Zig **0.17.1**, Node **v24.24.0**. `zig`가 없는 환경(CI 스크립트 셀프테스트 러너 등)에서는 `build.sh`가 빌드를 건너뛰고 exit 0으로 끝난다(저장소 스크립트 표준).
- 재빌드 sha256 **동일 일치** 확인: `51c1ad764a25c1790c7f1b302cc48c76ca661dd7e88bee7a52bf6df2f9d0959d`.
- `WebAssembly.Module.imports` = **0**, `WebAssembly.validate` = true, export 12개 확인(테스트 첫 절).
- 기존 `WkadbPolicyTest.kt` **15개 @Test 케이스**의 동작을 게스트 계약 테스트가 1:1 포트해 검증한다(기본 OFF·owner-only 스위치·create 인자·displayFlags·create 프리플라이트 13종·금융앱·루프백·launch display 0 금지·포커스·재부팅 만료·상태 모델·status JSON).

### 계약 테스트 범위 (266 체크)

| 절 | 내용 |
|---|---|
| 0 | ABI 상수 6종 (`abi.version 0`, forbidden 4630, base 11721, maxDisplays 1, shellUid 2000, minSdk 33) |
| 1 | 기본 OFF(status `disabled`·`owner_opt_in_off`, create/launch/input 거부), actor 권한(OWNER만 enable, OWNER/NOTIFICATION만 disable) |
| 2 | create 인자 기본값 1080×1920@420/300초, 최소/최대, 범위·타입·미등록 키 거부 |
| 3 | displayFlags SDK 33(11721)·34/35(28105), FORBIDDEN 0비트, TRUSTED·OWN_FOCUS, SDK 32 거부 |
| 4 | create 프리플라이트 13종 거부(play/sdk/금융 전면/잠금/Shizuku/재부팅/한도/uid/trusted/opt-in) |
| 5 | 금융앱 8패키지 + 한·영 키워드/라벨 감지, launch `sensitive_app_refused`, 민감 상태 경고 |
| 6 | 루프백 허용 4(`127.0.0.1`/`::1`/`localhost` 대소문자), 거부 13(변형·매핑 IPv6·호스트명 등), endpoint |
| 7 | launch 구조화 의도(displayId>0 활성만, `0`·미등록·주입 거부), input tap/swipe/keyevent 의도, 호스트 gate·argv |
| 8 | 포커스 탈취(`phone_focus_stolen`)·grant 변경 |
| 9 | 재부팅 만료(`bootChanged`)·Shizuku/무선 ADB 복구 문구 |
| 10 | 상태 모델 6종(`disabled`/`shizuku_missing`/`shizuku_stopped`/`permission_required`/`ready`/`reboot_expired`)·status JSON |
| 11 | ADB 24 B 헤더: CNXN 정상, 매직·명령·1 MiB 초과·짧음·헥스 오류 |
| 12 | **호스트 불변식**(교차 리뷰 #1~#5): 플래그 비트 주입·TRUSTED 누락·uid 0·stale generation·display 0·암시적 Intent·리터럴 루프백·자기 NSD 포트·감사 seq/주입 차단 |

## 교차 리뷰 5건 반영 (폰 `agy`, 2026-12-29)

| # | 지적 | 반영 |
|---|---|---|
| 1 | 게스트의 원시 argv·정책 결정을 호스트가 그대로 신뢰 → Confused Deputy | 게스트는 `launch`/`input`에 **argv를 반환하지 않고** `{displayId, packageName, component, explicitComponentOnly}` / `{displayId, gesture, args}` 구조화 의도만 반환. 호스트가 고정 템플릿으로 argv를 직접 조립(`hostBuildLaunchArgv`, `hostGateInput`) |
| 2 | Shizuku `uid 0` 루트 승격, 금지 `displayFlags` 주입, `displayId 0` 폴백 | 호스트가 `uid == 2000` 강제, `hostCanonicalFlags`로 플래그 재계산 + `SAFE_MASK` 밖/`FORBIDDEN_FLAGS` 1비트 거부 + `TRUSTED` 필수, 호스트 활성 맵의 `> 0` displayId만 허용(0 폴백 없음) |
| 3 | 금융앱 정적 블랙리스트 우회(별칭·암시적 Intent·런타임 전이) | 게스트 휴리스틱은 보조. 호스트는 명시적 컴포넌트만 해석·실행하고 실행 후 최상위 창이 금융앱/`FLAG_SECURE`면 즉시 해제(PR-B/C) |
| 4 | 루프백 검사 우회·로컬 포트 SSRF | 게스트 검사는 1차. 호스트는 호스트명·DNS 거부, 리터럴 `127.0.0.1`만, 자기 NSD가 알린 포트만 허용(`hostGateLoopback`). 1단계 매니페스트엔 `adb.loopback` 미선언 = DENY |
| 5 | sha256 핀 TOCTOU·감사 누락/위조 | 호스트가 자산을 `ByteArray` 1회로 읽어 pin 대조 후 그 바이트로 컴파일(PR-B). 감사는 호스트 단일 `dispatch`에서 pre/post append-only JSONL + 단조 seq, 게스트 문자열 이스케이프(`HostAudit`) |

`TRUSTED` 비트는 shell uid로 타 앱 액티비티를 호스팅하는 데 필요하므로 유지하고, `ALWAYS_UNLOCKED`/`SECURE`만 절대 금지한다.

## PR 로드맵

1. **PR-A (이 PR, 동작 변경 0)**: 게스트 소스·빌드·계약 테스트 266·매니페스트 pin. 앱 런타임은 아직 게스트를 호출하지 않음.
2. **PR-B (호스트 어댑터+핀+감사)**: `WkadbGuestHost`(Kotlin 또는 Node 24 worker, `wk_host/0` Phase 1), APK 자산 1회 로드+sha256 pin+`(id, sha256)` 동의, `CapabilityAudit`(pre/post JSONL·단조 seq·이스케이프), `hostGate*` 구현. `wkadb_status`/`wkadb_create` 판정만 게스트로 이관(기본 OFF 유지).
3. **PR-C (launch/close/input 이관)**: 구조화 의도 → 호스트 argv 조립 전환, `displayId > 0` 활성 맵 토큰, 실행 후 최상위 창 금융/`FLAG_SECURE` 감시·즉시 해제, 포커스 가드. 중복 Kotlin 정책 제거(또는 wasm 단일 소스 + JVM 패리티 시험만 잔존). `McpActionGate`/`Distribution` 계약 불변.
4. **PR-D (2단계 ADB, 선택)**: 게스트 ADB 헤더/셸 파서 + `adb.loopback` capability(호스트 TLS/SPAKE2/RSA, 리터럴 `127.0.0.1` + 자기 NSD 포트만). 기본 OFF·미선언 시 비활성.

## 정직한 한계

- 금융앱 탐지는 여전히 **온디바이스 휴리스틱**(패키지 목록 + 키워드)이라 완전한 차단을 보장하지 않는다 — 호스트의 명시적 컴포넌트 해석·최상위 창 감시·`FLAG_SECURE` 규칙과 함께 심층 방어로 쓴다.
- WASM은 커널 샌드박스가 아니다. 호스트 프로세스는 `wk_node_args`·`wkguard.c`·`wkfs.c` 최후 가드와 기존 `McpActionGate`를 그대로 유지한다.
- 2단계 ADB 파싱·루프백은 게스트 파서/게이트 모델까지만이고 실제 Shizuku/무선 ADB 장치 동작·`ADD_TRUSTED_DISPLAY`·Node 24 worker 내 로드는 이 PR 범위 밖(미검증)이다. 프로토는 로컬 Node 24에서만 실행했다.
- 이 PR은 기존 앱 동작을 만지지 않는다(순수 추가). 게스트는 아직 런타임에 연결되지 않았다.

추적: #1432
