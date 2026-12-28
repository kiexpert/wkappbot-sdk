# 🎙️ SpeakTool.kt 교차엔진 집중합성 프로토 설계 (읽기 전용 점검 + 최소 설계안)

> **English summary.** Design note for targeted synthesis of weak syllable pairs through the Android speak tool; nothing is implemented. `experiments/rank15-pool/`, `experiments/rank15-english/` and `notes/` referred to below are local and not published.

작성: 2026-12-28 KST
대상: `kiexpert/wkappbot-sdk` **`origin/main` `90a339a1717653a88d3947ae4ef746391b52dcc9`** (읽기 전용 `git show`만 사용)
요구: 앱의 speak 도구에 꼭 필요한 만큼의 합성 기능을 넣는 프로토타입 (약점 음절/쌍 집중 합성 + eSpeak 외 교차 엔진 검증셋)

> **절대 규칙 준수**: 이번 작업에서 폰의 `speak`(스피커 재생) 호출 **0회**, 프로덕션 코드·`rank15` 자산 **무변경**, `git push` **없음**. 저장소는 `git show origin/main:<path>` 읽기만 했고 워킹트리 `git status` 깨끗함(작업 트리는 `exp/rank15-round4-20261228` 브랜치 그대로).

---

## 0. 한 줄 결론

| 항목 | 결론 |
|---|---|
| `SpeakTool.kt` 현황 | `android-appbot/app/src/main/java/kr/kivilab/appbot/SpeakTool.kt` 94줄. Android `TextToSpeech.speak()`만 감싼 호스트 도구. 파라미터 `text`·`language`·`rate`·`wait`·`stop` 5개. `pitch`·`voice`·큐 제어·파일 합성 **없음**. |
| 무음 WAV 추출 | **가능**. `TextToSpeech.synthesizeToFile(CharSequence, Bundle, File, String)`(API 21+, 앱 minSdk 26) → 프레임워크 `FileSynthesisCallback`이 **RIFF/WAVE(PCM) 파일만 기록, 스피커 재생 경로 없음**. 앱 전용 캐시(`cacheDir/speak-synth/`) 사용, 권한 0. |
| 16 kHz mono PCM 경로 | WAV 헤더 파싱(엔진별 표본율·채널 상이) → 모노 다운믹스 → **Hann 창 sinc 리샘플(16 kHz)** → `ShortArray` → **기존 `RetrySoundCode.sketch()`**(=`rank15_core.sketch()`와 동일 산술) → `frames_blob`(u16le, ≤128코드=≤256 B). 결과 JSON은 1 KB 내외라 MCP로 그대로 회수 가능(원음 전송 불필요). |
| 교차 엔진 가치 | 현재 `main_pool.sqlite` **82,970행 전부 eSpeak**(espeak-wasm 78,200 + espeak-native 4,770, `source` 2종뿐). Android TTS(Google/Samsung 등)는 **완전히 다른 합성기** → 첫 비-eSpeak 독립 검증셋. **갤러리·훈련에는 절대 섞지 않는 검증 전용**. 단 Android TTS는 **normal 모드만**(whisper 목소리 없음), 합성음이지 사람 아님. |
| `main_pool.sqlite` 매핑 | **ALTER TABLE 0건**. 기존 컬럼 재사용: `source='android-tts'`, `origin='ANDROID_TTS_R1'`, `round='android-r1'`, `mode='normal'`, `noise='clean'`, `tags`에 `"무노이즈"` 포함, `stretch_kind='tts-rate'`(rate≠1) / `'none'`, `synth_ver='android-tts:<enginePkg>/<voiceName>'`, `sha256=pool_ingest.sha_key(...)`. |
| 최소 diff | `SpeakTool.kt` **+5줄(삭제 0, 기본 OFF 실험 파라미터 3개: `synth=false`, `pitch=1.0`, `voice=""`)** + 새 파일 `SpeakSynth.kt`(무음 합성·WAV 파싱·리샘플·스케치·JSON). 기존 `speak` 동작 100% 불변. |
| 실행 전 알아 둘 것 | 코드 추가이므로 **OTA(서명 데이터 교체)로는 못 넣는다 — APK 1회 빌드·설치 필요(사용자 승인 사안)**. 이번 작업은 설계 노트만 산출. |

---

## 1. `SpeakTool.kt` 현재 상태 (origin/main `90a339a`)

### 1.1 위치·크기·등록
- 파일: `android-appbot/app/src/main/java/kr/kivilab/appbot/SpeakTool.kt` (94줄, `object SpeakTool`)
- 호스트 소유 도구로 `McpServer.kt`에서 노출·디스패치:
  - `McpServer.kt:890` (코어 인벤토리에 없으면 추가), `:929` (전체 스키마 목록에 추가)
  - `McpServer.kt:1212`: `SpeakTool.call(applicationContext, name, a)?.let { return textResult(it, ...) }` — signed core보다 먼저 호스트가 처리
- 액션 게이트: `speak`는 행동 도구(`McpActionGate` action 목록·`McpActionGateTest.kt:100,153`). 온로드 + 3단어 이상 스킬 검색으로 세션이 열려야 실행됨 — `synth=true`도 같은 `speak` 도구라서 같은 게이트를 그대로 탄다(우회 없음).
- 매니페스트: `AndroidManifest.xml:40-43`에 이미 `<queries><intent><action android:name="android.intent.action.TTS_SERVICE" /></intent></queries>` 있음(Android 11+ 엔진 가시성 OK). **TTS 관련 권한은 없음**(TTS는 권한 불필요).
- 빌드: `app/build.gradle.kts:44,48,49` → `compileSdk 34`, `minSdk 26`, `targetSdk 34` (API 21+ `synthesizeToFile(CharSequence, Bundle, File, String)` 사용 가능).

### 1.2 현재 스키마 파라미터 (`SpeakTool.kt:20-26`)
| 파라미터 | 타입 | 설명/동작 |
|---|---|---|
| `text` | string | 말할 텍스트. blank 금지(`:69`), `TextToSpeech.getMaxSpeechInputLength()` 초과 거부(`:71-72`) |
| `language` | string | BCP-47(예: `ko-KR`). `Locale.forLanguageTag` → `setLanguage`; `LANG_MISSING_DATA`/`LANG_NOT_SUPPORTED`면 `language_unavailable`(`:75-79`) |
| `rate` | number | 0.5..2.0으로 clamp, 기본 1.0 → `setSpeechRate`(`:73,80`) |
| `wait` | boolean | 기본 true. false면 `queued:true` 즉시 반환(`:87`) |
| `stop` | boolean | true면 `tts?.stop()` 후 `stopped:true`(`:67`) |

**없는 것**: `pitch`, `voice` 선택, `QUEUE_*` 선택(항상 `QUEUE_FLUSH` `:86`), `synthesizeToFile`/WAV, 파일 출력, 결과의 텍스트 에코(의도적: 주석 `:16` “The answer never echoes the text.”).

### 1.3 실행 흐름 (`run()` `:66-93`)
1. `stop` 처리(`:67`) → `text` 검증(`:68-69`) → 최대 길이 검증(`:71-72`) → `rate` 계산(`:73`)
2. `engine(ctx)`(`:39-59`): 메인 스레드에서 `TextToSpeech` 생성, `CountDownLatch` 6초 대기(`:49`), 실패 시 `no_engine`(`:74`). `tts` 싱글턴 캐시(`:32,40,56`).
3. `UtteranceProgressListener`(`:51-55`): `onDone`→latch countDown, `@Deprecated onError(String)`→`failed[utteranceId]=true`+countDown. (API 21+ `onError(String,int)`는 기본 구현이 deprecated `onError(String)`으로 위임하므로 동작은 함.)
4. `setLanguage`(`:77-78`) → `setSpeechRate`(`:80`) → `id="appbot-"+nanoTime`(`:81`) → `done[id]=latch`(`:82-83`)
5. `e.speak(text, QUEUE_FLUSH, null, id)`(`:86`) → `wait` 대기 `min(90s, 10s + len*120ms)`(`:88-89`) → 실패면 `speak_failed`(`:90`) → 결과 `{ok, spoken, characters, maxCharacters, waitedMs}`(`:91`). 성공 결과에도 **텍스트는 넣지 않음**.

### 1.4 재사용할 기존 자산 (새로 만들지 않는다)
- **Rank15 스케치 Kotlin 프로덕션 포트**: `android-appbot/app/src/main/java/kr/kivilab/appbot/ui/DeferredRecognitionQueue.kt:14` `internal object RetrySoundCode`
  - `FRAME=512`, `HOP=160`, `MAX_CODES=128`(`:15-17`), 8밴드 경계 `70..11197 Hz`(`:18-19`), Hann `0.5-0.5cos(2πi/511)`(`:19`)
  - `fun sketch(pcm: ShortArray, count: Int): List<Int>`(`:27`): `count in 1..minOf(pcm.size, 288000)`(`:28`), `count < 512` → 빈 리스트(`:29`), 파워 < `FRAME*1e-6` 프레임 스킵(`:46`), 상위 5밴드 3비트×5 u16 코드
  - **`rank15_core.py`(`experiments/rank15-expansion/rank15_core.py:23-42,86-114`)와 동일 산술**(512/160/128/floor `512e-6`/동일 밴드 경계). `internal`은 같은 앱 모듈이면 패키지 무관 접근 가능 → `kr.kivilab.appbot.SpeakSynth`에서 그대로 호출 가능.
- **풀 적재 헬퍼** (로컬, 미공개): `experiments/rank15-pool/pool_ingest.py` — `sha_key()`, `tags_for()`, `insert_rows()`(INSERT OR IGNORE), `connect()`(WAL·busy_timeout 15000), 스키마는 `experiments/rank15-pool/SCHEMA.md`.
- **영어 라벨/최소쌍 메타** (로컬, 미공개): `experiments/rank15-english/en_labels.json` (358라벨, 85 최소쌍 `pair_id`·`contrast` 포함) — 영어 배치를 그대로 뽑아 쓸 수 있음.

---

## 2. 무음 WAV 추출 가능 여부 — **Yes**

### 2.1 API 사실 (근거: Android Developers `TextToSpeech`, AOSP `FileSynthesisCallback`)
- `public int synthesizeToFile(CharSequence text, Bundle params, File file, String utteranceId)` — **API 21+**, `minSdk 26` OK. 비동기(큐에 넣고 즉시 반환), 완료/오류는 `UtteranceProgressListener`로 통지(공식 문서도 리스너 권장).
- **스피커 재생 없음**: 프레임워크 `FileSynthesisCallback`이 오디오 데이터를 `FileChannel`(WAV)로만 기록한다(AOSP `core/java/android/speech/tts/FileSynthesisCallback.java` — “Speech synthesis request that writes the audio to a WAV file”, 44바이트 RIFF/WAVE 헤더 작성, `done()`에서 헤더 패치 후 `dispatchOnSuccess`). `AudioTrack` 생성/재생 경로 없음 → **소리 안 남**.
- 출력 형식: RIFF/WAVE, **PCM** (헤더 `WAV_FORMAT_PCM=0x0001`), 표본율·채널·비트는 **엔진 재량**. 프레임워크 `onBeginSynthesis(utteranceId, sampleRateInHz, audioFormat, channelCount)`가 실제 값을 알려줌. 실측 사례로 Google/Samsung 엔진은 `.wav`를 쓰고 22,050 Hz·모노·16-bit가 흔함. → **표본율/채널을 하드코딩하지 말고 WAV 헤더를 파싱**한다.
- 파라미터 전달: `setSpeechRate()`/`setPitch()`/`setVoice()`/`setLanguage()`는 공개 API(엔진 인스턴스 상태). `Engine.KEY_PARAM_RATE/PITCH`는 `@hide`이므로 쓰지 않는다. `synthesizeToFile`에는 빈 `Bundle()`(또는 공개 상수만) 전달.
- 파일 위치: `context.cacheDir/speak-synth/<utteranceId>.wav` — 앱 전용 저장소라 **저장 권한 불필요**, 다른 앱 접근 불가.
- 글자 수 상한: `getMaxSpeechInputLength()`(현재 `SpeakTool`이 이미 검사 `:71-72`). 단일 음절/단어 프로토에는 무관.

### 2.2 음성 선택 규칙 (오프라인·무전송)
1. `e.voices`(=`getVoices()`, API 21+)에서 필터:
   - `!voice.isNetworkConnectionRequired` (**네트워크 목소리 금지** — 발화 텍스트가 Google 서버로 안 가게, 오프라인 재현성 확보)
   - `TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED`(`"notInstalled"`) 미포함(데이터 설치된 목소리만)
   - `language`가 주어지면 `voice.locale.language == Locale.forLanguageTag(language).language` (국가까지 맞으면 우선)
   - `voice`(실험 파라미터)가 주어지면 `voice.name` 정확 일치
2. 우선순위: locale 정확 일치 → `Voice.QUALITY_HIGH` → `Voice.LATENCY_NORMAL`.
3. `e.setVoice(voice)`가 `SUCCESS`인지 확인, 이어서 `e.setLanguage(locale)` 결과가 `LANG_MISSING_DATA/LANG_NOT_SUPPORTED`면 `language_unavailable`.
4. 오프라인 설치 목소리가 없으면 `no_offline_voice`로 실패(네트워크 목소리로 몰래 폴백하지 않음). 엔진 패키지(`e.defaultEngine`)와 목소리 이름·locale·networkRequired를 결과에 기록 → 무엇이 실제로 만들었는지 증거 확보.

### 2.3 WAV → 16 kHz mono S16 PCM 리샘플링 경로
1. **WAV 파싱** (`SpeakSynth` 내부 또는 `Wav` 헬퍼):
   - `RIFF`/`WAVE` 확인, 12바이트부터 청크 순회: `fmt `(audioFormat u16, channels u16, sampleRate u32, byteRate u32, blockAlign u16, bitsPerSample u16), `data`(offset, size; 0xFFFFFFFF/파일 끝 초과는 파일 길이로 clamp).
   - 16-bit PCM LE → `short / 32768f`. 8-bit unsigned → `(b-128)/128f`. 32-bit float(format 1 + 32bit인 프레임워크 특성)는 `Float.fromBits`로 구분 시도, 미지원이면 `wav_unsupported`.
   - 채널 2 이상이면 채널 평균으로 모노 다운믹스.
2. **16 kHz 리샘플** (표본율 ≠ 16,000일 때만):
   - 권장(프로토 기본): **Hann 창 sinc 보간** — 반폭 H=16탭, 다운샘플링 시 안티에일리어스 컷오프 ≈ 7.6 kHz(0.475×16k), 업샘플링 시 0.45×src. 출력 길이 `round(n * 16000 / srcHz)`. 단일 음절(0.3~1 s, 출력 ~1.6만 샘플 × 32탭 ≈ 0.5M MAC)은 폰에서 수 ms.
   - 단순 선형보간은 **쓰지 않을 것**(22.05/24/44.1/48 kHz → 16 kHz 다운샘플에서 8 kHz 이상이 접혀 Rank15 상위 밴드를 오염).
   - 참고(정확도 패리티 경로): 기존 eSpeak 파이프라인은 호스트 FFmpeg로 `-ac 1 -ar 16000 -c:a pcm_s16le` 변환했다. 첫 WAV 1~2개는 호스트에서 `ffmpeg -y -i in.wav -ac 1 -ar 16000 -c:a pcm_s16le out16k.wav` 후 `rank15_core.sketch(pcm)`과 프레임 일치율을 비교해 리샘플 품질 차이를 수치화한다(차이가 크면 호스트 경로로 전환, 또는 sinc 탭 상향).
3. **스케치**: `RetrySoundCode.sketch(pcm16k, pcm16k.size)` → `List<Int>`(1..128개) → 리틀엔디언 u16으로 pack(= `rank15_core.pack_codes`와 동일) → `frames_blob`.
   - 주의: `RetrySoundCode.sketch`는 `count < 512`면 빈 리스트, 288,000 샘플(18 s) 상한, 파워 < `512e-6` 프레임 스킵. 빈 결과는 `too_short`/`silent_audio` 오류로.
   - **패딩 없음**: eSpeak 파이프라인은 200 ms 0-패딩 후 atempo 했지만, Android TTS는 엔진 출력 그대로(앞뒤 무음은 파워 플로어가 자연히 스킵). `extra.pad = "none"`으로 기록.
4. **회수(전송)**: 결과 JSON의 `frames.blobU16leB64`(≤256 B → base64 ≤344자)만 MCP 응답으로 받는다. **원음 WAV/PCM은 밖으로 내보내지 않아도 됨**(합성음이지만 최소 전송 원칙). WAV는 스케치 후 삭제(디버그 시에만 캐시 잔존).

### 2.4 무음(WAV) 경로 제어 흐름 (요구사항)
- `SpeakSynth`는 **전용 `TextToSpeech` 인스턴스**를 하나 따로 만든다(메인 스레드 생성 + 6 s 대기, `SpeakTool`의 `tts`·`done`·`failed` 상태와 분리). 이유: `setVoice`/`setLanguage`/`setPitch`는 인스턴스 전역 상태라 기존 `speak` 발화 상태를 오염시킬 수 있음.
- 리스너: `onDone(id)` → 성공 latch, `onError(id, errorCode)` → 실패 사유 기록 후 latch, `onStop(id, interrupted)` → 실패 처리. 대기 상한 `min(90s, 15s + len*120ms)`.
- 반환 전 검증: `wav.isFile && wav.length() > 44`, `synthesizeToFile(...) == TextToSpeech.SUCCESS`, 파일 존재. 실패 코드: `no_engine`, `no_offline_voice`, `voice_unavailable`, `language_unavailable`, `synth_failed`, `wav_unsupported`, `too_short`.
- **절대 `e.speak(...)`를 호출하지 않는다**(`SpeakSynth` 안에는 `speak` 호출 자체가 없음). `stop=true`면 전용 인스턴스 `stop()`.

---

## 3. 교차 엔진 가치 + `main_pool.sqlite` 최소 매핑

### 3.1 왜 독립 검증인가 — 현재 풀은 “전부 eSpeak”
2026-12-28 17:24 KST `main_pool.sqlite` 읽기 전용 스냅샷:

| source | lang | rows |
|---|---|---:|
| espeak-wasm | ko | 74,620 |
| espeak-native | ko | 4,770 |
| espeak-wasm | en-us | 3,580 |
| **합계** | | **82,970** (`distinct source` = `espeak-native`, `espeak-wasm` 뿐) |

- 지금까지의 “독립 실현(gen2)”도 **같은 eSpeak**(`ko`/`ko+whisper`, 속도 120/200 wpm)이라 엔진 계열이 같다. 같은 합성기로 만들고 같은 합성기 갤러리로 채점하면 **합성기 고유 착시**가 남는다(사용자도 지적한 함정).
- Android TTS(기기의 Google Speech Services / Samsung TTS 등)는 **음향 모델·보코더·운율이 전혀 다른 별개 엔진** → `source='android-tts'`로 쌓으면 **eSpeak와 완전히 독립된 교차 엔진 검증셋**이 된다. 역할:
  1. **검증 전용(holdout)**: 질의 = `source='android-tts'`, 갤러리 = eSpeak(`origin`/`source`가 eSpeak인 행만, `android-tts` 제외). **갤러리·훈련에 섞지 않는다**(섞으면 독립성이 사라짐).
  2. eSpeak 고유 결함 식별: 예) eSpeak normal은 `사/싸·서/써·소/쏘·수/쑤·스/쓰·시/씨` 6쌍이 **바이트 동일**이라 동등부류로 묶었는데, Android TTS가 ㅅ/ㅆ을 실제로 구분하는지 확인 → 동등부류 가정 재검토 근거.
  3. 약점 집중: 8차 오류 분해에서 normal 초성만 오류가 최대(gen2 baseline normal 970/6,512), 상위 혼동 `ㅆ→ㅅ, ㅂ→ㅍ, ㅍ→ㅂ, ㄴ→ㄱ, ㄷ→ㄸ, ㅃ→ㅂ` / whisper `ㅆ→ㅅ, ㅂ→ㅍ, ㅅ→ㅆ, ㅍ→ㅂ, ㄷ→ㅃ, ㅂ→ㅃ`; 종성은 **ㅇ**(종성만 오류 8.8%)·**ㄱ**(G1 atempo 종성만 32.2%)이 최난. 영어는 종성 폐쇄음 `t/d·k/g·p/b`·onset cluster·`need/neat` 류. 이 쌍만 골라 “필요한 만큼” 합성.
- **한계(정직)**:
  - Android TTS에는 **whisper 목소리가 없다** → `mode='normal'`만 가능. 실제 속삭속기(whisper) 검증은 아니며, normal 모드 교차 검증이다(다행히 normal이 strict·equiv 모두 더 어려운 모드: 8차 gen2 baseline normal strict 65.5% vs whisper 83.6%).
  - 여전히 **합성음**이며 사람 속삭임 0건. “사람 속삭임 정확도”라고 쓰면 안 됨.
  - Android `setSpeechRate`는 합성 속도(운율·길이 변화)이지 `atempo`(시간 늘리기)와 동일 연산이 아님 → `stretch_kind='tts-rate'`로 구분하고 atempo로 표기하지 않는다.
  - 엔진·목소리에 따라 neural TTS는 같은 입력도 출력이 달라질 수 있음(좋은 점: 실제 다중 실현; 주의: `frames_sha256`이 달라져 재실행 시 새 행으로 쌓임 — 의도된 동작, 100만 건 미만 프루닝 금지 규칙과 일치).

### 3.2 최소 스키마 매핑 — **스키마 변경 0건** (기존 `tokens` 컬럼 재사용)

`experiments/rank15-pool/SCHEMA.md`의 `tokens` 테이블 그대로. 새 컬럼/새 테이블/마이그레이션 없음.

| 컬럼 | 값 | 비고 |
|---|---|---|
| `sha256` | `pool_ingest.sha_key(lang, label, mode, noise, speed, stretch_kind, frames_sha256, origin, origin_row)` | 멱등 키(UNIQUE, INSERT OR IGNORE) |
| `lang` | `ko` / `en-us` | 논리 분리 유지 |
| `label` | TTS에 넣은 정확한 문자열(한글 음절 1자 또는 영어 단어) | 결과 JSON은 텍스트를 에코하지 않음 → 배치 스크립트가 라벨을 보관 |
| `codepoint` | ko: `ord(label)`(한글 음절) / en: `NULL` | `en-r1`과 동일 |
| `mode` | `normal` | Android TTS whisper 없음. `whisper`로 위장 금지 |
| `noise` | `clean` | 무노이즈 합성 |
| `speed` | `1`, `1.5`, `2` 등 (`f"{rate:g}"`) | SpeakTool clamp 0.5..2.0 |
| `stretch_kind` | rate=1 → `none`, 그 외 → **`tts-rate`** | `atempo`와 구분(다른 연산) |
| `source` | **`android-tts`** | 지시대로 통일 |
| `synth_ver` | `android-tts:<enginePackage>/<voiceName>` (예: `android-tts:com.google.android.tts/ko-kr-x-...`) | 어떤 엔진·목소린지 필터 가능 |
| `round` | `android-r1` | 배치 회차 |
| `tags` | `["무노이즈", "android-tts", "cross-engine", "synthetic", "targeted-synth", "voice:<slug>", "speed:<r>x", "weak-pair:<id>"]` | **`"무노이즈"` 필수**. `weak-pair`는 선택 |
| `frames_blob` | Rank15 코드 u16le (`RetrySoundCode.sketch` 결과 pack) | 길이 2..256 B |
| `code_count` | 코드 수 1..128 | `len(blob)//2`와 일치 검증 |
| `frames_sha256` | `sha256(frames_blob)` | 결과 JSON의 `frames.sha256`과 일치 검증 |
| `pcm_sha256` | 16 kHz mono S16LE PCM의 `sha256` | 결과 JSON `pcm16k.sha256` |
| `rate_requested` | float(rate) | 예: 1.0, 1.5 |
| `rate_observed` | `NULL`(프로토) | 선택: 같은 라벨·목소리 rate=1 대비 샘플 수 비율 |
| `canonical_id` | `NULL` | 신규 라벨 |
| `origin` | **`ANDROID_TTS_R1`** | 배치(대량)별로 R2 확장 가능 |
| `origin_row` | 배치 JSONL 내 0-기반 순번(정렬된 라벨/rate 순) | 재적재 멱등성 |
| `extra` | JSON: `{batch_id, engine_package, voice_name, voice_locale, voice_quality, network_required:false, wav:{sample_rate_hz,channels,bits,ms,sha256}, resample:{method,from_hz,to_hz}, pitch, speech_rate, text_len, weak_pair, pad:"none"}` | 원문 텍스트는 넣지 않아도 됨(라벨과 동일) |
| `pool_meta` | `last_ingest_android_tts_utc` 추가(INSERT OR REPLACE) | 기존 관례 |

**풀 규칙 준수**: ① 100만 건 미만 프루닝·클러스터링·대표선발·삭제 없음. ② 중복 제거는 `sha256 UNIQUE` + `INSERT OR IGNORE`만. ③ `noise='clean'` ↔ `tags`에 `"무노이즈"` 필수(적재 후 위반 0건 확인). ④ `WAL`·`busy_timeout=15000` 기존 `pool_ingest.connect()` 사용. ⑤ 원본 `rank15` 자산 불변.

### 3.3 수집 JSONL 행 모양 (오케스트레이터가 `speak` 응답을 그대로 보관)
```json
{"label":"각","lang":"ko","rate":1.0,"pitch":1.0,"weak_pair":"coda:ㄱ/ㅇ",
 "resp":{"ok":true,"synth":true,"silent":true,"characters":1,"rate":1.0,"pitch":1.0,
   "engine":"com.google.android.tts","voice":"ko-kr-x-...","locale":"ko-KR","networkRequired":false,
   "wav":{"sampleRateHz":22050,"channels":1,"bits":16,"ms":742,"sha256":"..."},
   "pcm16k":{"samples":11872,"sha256":"..."},
   "frames":{"codeCount":47,"sha256":"...","blobU16leB64":"..."},
   "resample":{"method":"sinc32","fromHz":22050,"toHz":16000},
   "waitedMs":412}}
```

### 3.4 최소 적재 스크립트 스켈레톤 (`experiments/rank15-pool/android_tts_ingest.py`, 실행은 다음 단계)
```python
#!/usr/bin/env python3
"""Ingest Android-TTS cross-engine synthetic rows (clean, "무노이즈") into main_pool.sqlite.
No schema change; INSERT OR IGNORE; no pruning. Usage: android_tts_ingest.py FILE.jsonl BATCH_ID LANG VOICE_SLUG"""
import base64, hashlib, json, pathlib, sys
sys.path.insert(0, 'experiments/rank15-pool')
import pool_ingest as P

ORIGIN, ROUND, SOURCE = 'ANDROID_TTS_R1', 'android-r1', 'android-tts'

def rows_from_jsonl(path, batch_id, lang, voice_slug):
    out = []
    for i, line in enumerate(pathlib.Path(path).read_text(encoding='utf-8').splitlines()):
        if not line.strip(): continue
        r = json.loads(line); resp = r['resp']
        assert resp.get('ok') and resp.get('synth') and resp.get('silent'), r['label']
        blob = base64.b64decode(resp['frames']['blobU16leB64'])
        fsha = hashlib.sha256(blob).hexdigest()
        assert fsha == resp['frames']['sha256'] and len(blob) == 2 * resp['frames']['codeCount']
        assert 2 <= len(blob) <= 256, len(blob)
        speed = f"{float(r['rate']):g}"
        skind = 'none' if float(r['rate']) == 1.0 else 'tts-rate'
        cp = ord(r['label']) if lang == 'ko' else None
        extra = {
            'batch_id': batch_id, 'engine_package': resp.get('engine'),
            'voice_name': resp.get('voice'), 'voice_locale': resp.get('locale'),
            'network_required': resp.get('networkRequired'),
            'wav': resp.get('wav'), 'resample': resp.get('resample'),
            'pitch': r.get('pitch', 1.0), 'speech_rate': float(r['rate']),
            'text_len': len(r['label']), 'weak_pair': r.get('weak_pair'), 'pad': 'none',
        }
        tags = P.tags_for('clean', ['android-tts', 'cross-engine', 'synthetic', 'targeted-synth',
                                    f'voice:{voice_slug}', f'speed:{speed}x']
                          + ([f"weak-pair:{r['weak_pair']}"] if r.get('weak_pair') else []))
        out.append({
            'sha256': P.sha_key(lang, r['label'], 'normal', 'clean', speed, skind, fsha, ORIGIN, i),
            'lang': lang, 'label': r['label'], 'codepoint': cp, 'mode': 'normal',
            'noise': 'clean', 'speed': speed, 'stretch_kind': skind, 'source': SOURCE,
            'synth_ver': f"android-tts:{resp.get('engine')}/{resp.get('voice')}", 'round': ROUND,
            'tags': json.dumps(tags, ensure_ascii=False), 'frames_blob': blob,
            'created_at': P.now_utc(), 'origin': ORIGIN, 'origin_row': i,
            'code_count': len(blob) // 2, 'frames_sha256': fsha,
            'pcm_sha256': resp['pcm16k']['sha256'], 'rate_requested': float(r['rate']),
            'rate_observed': None, 'canonical_id': None,
            'extra': json.dumps(extra, ensure_ascii=False),
        })
    return out

def main(jsonl, batch_id, lang, voice_slug):
    P.init(); conn = P.connect()
    try:
        rows = rows_from_jsonl(jsonl, batch_id, lang, voice_slug)
        ins, skip = P.insert_rows(conn, rows)
        conn.execute("INSERT OR REPLACE INTO pool_meta(key,value) VALUES (?,?)",
                     ('last_ingest_android_tts_utc', P.now_utc()))
        conn.commit()
        bad = conn.execute("SELECT COUNT(*) FROM tokens WHERE source='android-tts' "
                           "AND (noise!='clean' OR tags NOT LIKE '%무노이즈%')").fetchone()[0]
        print(f'rows={len(rows)} inserted={ins} skipped={skip} tag_violations={bad}')
    finally:
        conn.close()

if __name__ == '__main__':
    if len(sys.argv) != 5: print(__doc__); sys.exit(0)
    main(*sys.argv[1:5])
```

### 3.5 적재 후 검증 SQL (읽기 전용)
```sql
SELECT source, lang, COUNT(*) AS n, COUNT(DISTINCT label) AS labels
  FROM tokens GROUP BY 1,2 ORDER BY n DESC;
SELECT COUNT(*) FROM tokens WHERE source='android-tts' AND noise='clean' AND tags LIKE '%무노이즈%';
SELECT COUNT(*) FROM tokens WHERE source='android-tts'
   AND (code_count < 1 OR code_count > 128 OR length(frames_blob) != 2*code_count);
SELECT label, speed, COUNT(*) c FROM tokens WHERE source='android-tts'
  GROUP BY 1,2 HAVING c > 1 ORDER BY c DESC LIMIT 10;   -- 비결정 실현(중복 오류 아님) 확인
SELECT json_extract(extra,'$.voice_name') voice, COUNT(*) FROM tokens
  WHERE source='android-tts' GROUP BY 1;
-- 갤러리 오염 방지 확인(평가 스크립트가 반드시 제외)
SELECT COUNT(*) FROM tokens WHERE lang='ko' AND source NOT LIKE 'espeak-%';
```

### 3.6 첫 프로토 배치 — “약점 쌍만 필요한 만큼”
1차는 **한국어·영어 각 1목소리(오프라인) × rate 1.0**으로, 파이프라인 증명용 미니 배치(각 6라벨) → 성공 확인 후 약점 쌍 50~60라벨로 확장. `weak_pair` 태그로 묶는다.

**한국어(ko-KR) 약점 후보 (8차 오류 분해·7차 초성 대립쌍 기반)**
- 초성 혼동(ㅂ/ㅍ/ㅃ, ㄷ/ㄸ, ㄴ/ㄱ): `바, 파, 빠`, `다, 따`, `나, 가` (+ 대조 `사, 싸` — eSpeak normal 충돌 6쌍 확인용)
- 종성 ㅇ·ㄱ·없음(최난 종성): `강, 각, 가`, `방, 박, 바`, `공, 곡, 고`, `상, 삭, 사` (모두 현대 한글 음절; 단어 여부와 무관하게 음절 발음)
- (선택) 모음 잔여 오류 축: 8차에서 F3가 모음만 오류를 소폭 늘린 축 → 실제 혼동쌍은 `r8-analysis.json`에서 확인 후 3~4쌍 추가
- 7차 라벨 세트(19 초성 × 6 모음 = 114 CV, `ㅏㅓㅗㅜㅡㅣ`)를 그대로 부분 샘플링해도 됨(`실험` 파일에는 있지만 풀엔 `R7_PREONSET`으로 일부만 적재됨)

**영어(en-US) 약점 후보 (`experiments/rank15-english/en_labels.json` 최소쌍에서 발췌)**
- 종성 폐쇄음 t/d·k/g·p/b: `bad/bat`, `bag/back`, `cap/cab`, `dock/dog`, `buck/bug`, `need/neat`, `seed/seat`, `rice/rise`
- 비음/종성: `sin/sing`
- onset cluster·치찰: `stop/top`, `ship/chip`, `thin/tin`

**같은 라벨 반복 실현**: 목소리를 2개 이상 쓰거나 같은 목소리로 2회 합성하면 `frames_sha256`이 달라져 여러 실현이 풀에 쌓인다(멱등 키가 이를 허용). 비결정 neural TTS일수록 실현 다양성이 생김 → 좋은 검증셋.

### 3.7 (후속) 평가 프로토콜 스케치
- 질의 = `source='android-tts' AND mode='normal'`; 갤러리 = eSpeak(예: `origin IN ('WK15CAN2','WK15OBS2')`, `source LIKE 'espeak-%'`)만.
- 4차/8차 레시피(`k256` shortlist + fine DTW 등)로 strict/equiv top-1·top-5, 초성/모음/종성 오류 분해, 쌍 혼동행렬 산출 → eSpeak gen2 기준선(통합 β128 equiv 82.287 등)과 비교.
- **주의(중요)**: 8차 `F3(C_onset01)`·`trans` 보조 피처는 **PCM 파생 피처**인데 `main_pool.sqlite`에는 `frames_blob`만 있다. 1차 프로토는 **Rank15 기본(DTW/frames) 평가로 한정**하고, F3까지 보려면 WAV/PCM 보존 또는 F3 피처 벡터의 `extra` 기록이 별도 필요(2차 과제).
- **ㅅ/ㅆ 동등부류 재검토**: Android TTS가 `사`와 `싸`를 구분하면 eSpeak 전용 동등부류가 Android 검증에서는 과하게 관대해지므로 strict/equiv를 함께 보고한다.

---

## 4. (옵션) `SpeakTool.kt` 5줄 최소 diff 설계안 — **기본 OFF**

### 4.1 기존 파일 수정 diff (`+5줄, -0줄`)
```diff
--- a/android-appbot/app/src/main/java/kr/kivilab/appbot/SpeakTool.kt
+++ b/android-appbot/app/src/main/java/kr/kivilab/appbot/SpeakTool.kt
@@ -24,6 +24,9 @@
                 .put("rate", JSONObject().put("type", "number").put("description", "Speech rate 0.5..2.0, default 1.0"))
+                .put("pitch", JSONObject().put("type", "number").put("description", "Experimental; applied only when given. Pitch 0.5..2.0, default 1.0"))
+                .put("voice", JSONObject().put("type", "string").put("description", "Experimental (with synth=true). Voice name; empty = the language's offline default voice"))
+                .put("synth", JSONObject().put("type", "boolean").put("description", "Experimental, default false. Synthesize silently to an app-private WAV and return Rank15 frames instead of speaking aloud"))
                 .put("wait", JSONObject().put("type", "boolean").put("description", "Return after the speech finished (default true)"))
@@ -71,6 +74,7 @@
         val maxChars = TextToSpeech.getMaxSpeechInputLength()
         if (text.length > maxChars) return err("text_too_long", "The text-to-speech engine takes at most $maxChars characters; got ${text.length}.").put("maxCharacters", maxChars)
         val rate = if (a.has("rate")) a.optDouble("rate", 1.0).coerceIn(0.5, 2.0) else 1.0
+        if (a.optBoolean("synth", false)) return SpeakSynth.run(ctx, a)   // silent WAV only: never calls speak()
         val e = engine(ctx) ?: return err("no_engine", "No text-to-speech engine started on this phone (install or enable one in Settings > System > Languages > Text-to-speech).")
@@ -78,6 +82,7 @@
         }
         e.setSpeechRate(rate.toFloat())
+        if (a.has("pitch")) e.setPitch(a.optDouble("pitch", 1.0).coerceIn(0.5, 2.0).toFloat())
         val id = "appbot-" + System.nanoTime()
```

- **기본 OFF 보장**: `synth` 기본 false → `SpeakSynth`는 요청 시에만 실행. `pitch`는 넘길 때만 호출(그전 동작과 바이트 동일). `voice`는 `synth=true` 경로(`SpeakSynth`)에서만 소비 → 기존 `speak`는 인자 하나도 의미가 바뀌지 않는다.
- `text` 공백·최대 길이·`rate` clamp 검증은 `SpeakSynth.run` 호출 전에 이미 끝난 상태(`:68-73`)라 중복 검증 없음. `stop=true`도 `:67`에서 먼저 처리(기존 엔진 stop; 전용 인스턴스 stop은 프로토에서 필요 시 `SpeakSynth.stop()` 한 줄 — 선택).
- 도구 이름은 그대로 `speak`(새 도구 등록 없음) → `McpServer.kt`·액션 게이트·CoreRoute 불변. `synth=true` 호출도 `speak` 게이트를 정상 통과해야 한다.

### 4.2 새 파일 `android-appbot/app/src/main/java/kr/kivilab/appbot/SpeakSynth.kt` (기존 파일 밖으로 분리)
책임: 전용 `TextToSpeech` 생성 → 오프라인 목소리 선택 → `setVoice/setLanguage/setSpeechRate/setPitch` → `synthesizeToFile(text, Bundle(), File(cacheDir,"speak-synth/<id>.wav"), id)` → `onDone` latch 대기 → WAV 파싱 → 모노 다운믹스 → **Hann-sinc 16 kHz 리샘플** → `RetrySoundCode.sketch(pcm, pcm.size)` → u16le pack → 결과 JSON → WAV 삭제.

```kotlin
package kr.kivilab.appbot

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kr.kivilab.appbot.ui.RetrySoundCode
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/** Experimental, default OFF. Silent TTS synthesis to an app-private WAV via synthesizeToFile
 *  (never calls speak(), no speaker output), 16 kHz mono s16le resample, Rank15 sketch.
 *  The answer never echoes the text (same rule as SpeakTool). */
internal object SpeakSynth {
    private const val OUT_HZ = 16000
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    @Volatile private var engine: TextToSpeech? = null
    private val done = ConcurrentHashMap<String, CountDownLatch>()
    private val failure = ConcurrentHashMap<String, String>()

    private fun err(code: String, msg: String) =
        JSONObject().put("ok", false).put("error", code).put("message", msg)

    private fun ready(ctx: Context): TextToSpeech? { /* own TextToSpeech created on main, 6 s latch (SpeakTool:39-59과 동일 패턴),
        own listener: onDone → countDown, onError(id, code) → failure[id]="code=$code"; countDown, onStop → failure; */ }

    private fun pickOfflineVoice(e: TextToSpeech, wantLocale: Locale?, wantName: String?): Voice? =
        e.voices.filter { v ->
            !v.isNetworkConnectionRequired &&
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in v.features &&
                (wantName == null || v.name == wantName) &&
                (wantLocale == null || v.locale.language == wantLocale.language)
        }.sortedWith(compareByDescending<Voice> { wantLocale != null && it.locale == wantLocale }
            .thenByDescending { it.quality }.thenBy { it.latency })
            .firstOrNull()

    fun run(ctx: Context, a: JSONObject): JSONObject {
        val text = a.optString("text", "")
        val rate = if (a.has("rate")) a.optDouble("rate", 1.0).coerceIn(0.5, 2.0) else 1.0
        val pitch = if (a.has("pitch")) a.optDouble("pitch", 1.0).coerceIn(0.5, 2.0) else 1.0
        val langTag = a.optString("language", "").takeIf { it.isNotBlank() }
        val wantVoice = a.optString("voice", "").takeIf { it.isNotBlank() }
        val e = ready(ctx) ?: return err("no_engine", "No text-to-speech engine started on this phone.")
        val locale = langTag?.let(Locale::forLanguageTag)
        val voice = pickOfflineVoice(e, locale, wantVoice)
            ?: return err("no_offline_voice", "No installed offline voice matches (voice=$wantVoice, language=$langTag).")
        if (e.setVoice(voice) != TextToSpeech.SUCCESS) return err("voice_unavailable", "The engine refused voice ${voice.name}.")
        if (locale != null) {
            val r = e.setLanguage(locale)
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED)
                return err("language_unavailable", "The engine has no voice for $langTag.")
        }
        e.setSpeechRate(rate.toFloat()); e.setPitch(pitch.toFloat())
        val id = "synth-" + System.nanoTime()
        val wav = File(File(ctx.cacheDir, "speak-synth").apply { mkdirs() }, "$id.wav")
        val latch = CountDownLatch(1); done[id] = latch
        val t0 = System.currentTimeMillis()
        try {
            if (e.synthesizeToFile(text, Bundle(), wav, id) != TextToSpeech.SUCCESS)
                return err("synth_failed", "The engine refused the text.")
            val finished = latch.await(minOf(90_000L, 15_000L + text.length * 120L), TimeUnit.MILLISECONDS)
            failure.remove(id)?.let { return err("synth_failed", "The engine reported an error while synthesizing ($it).") }
            if (!finished || !wav.isFile || wav.length() <= 44) return err("synth_failed", "No WAV was written.")
            val pcm = Wav.toMono16k(wav.readBytes()) ?: return err("wav_unsupported", "The engine wrote an unsupported WAV.")
            val codes = RetrySoundCode.sketch(pcm.samples, pcm.samples.size)
            if (codes.isEmpty()) return err("too_short", "The synthesized audio was too short or silent for a Rank15 sketch.")
            val blob = u16le(codes)   // little-endian u16 per code, same as rank15_core.pack_codes
            val out = JSONObject().put("ok", true).put("synth", true).put("silent", true)
                .put("characters", text.length).put("rate", rate).put("pitch", pitch)
                .put("engine", e.defaultEngine).put("voice", voice.name)
                .put("locale", voice.locale.toLanguageTag()).put("networkRequired", voice.isNetworkConnectionRequired)
                .put("wav", pcm.wavInfo.toJson())
                .put("pcm16k", JSONObject().put("samples", pcm.samples.size).put("sha256", pcm.sha256))
                .put("frames", JSONObject().put("codeCount", codes.size)
                    .put("sha256", sha256(blob)).put("blobU16leB64", b64(blob)))
                .put("resample", JSONObject().put("method", "sinc32").put("fromHz", pcm.wavInfo.sampleRateHz).put("toHz", OUT_HZ))
                .put("waitedMs", System.currentTimeMillis() - t0)
            wav.delete()   // raw synthesis audio is not kept
            return out
        } finally { done.remove(id); failure.remove(id) }
    }
    // Wav.parse(bytes): RIFF/WAVE fmt+data → {sampleRateHz, channels, bits, ms, sha256, pcm floats}
    // Wav.toMono16k(): mono downmix → Hann-windowed sinc (H=16 taps, anti-alias cutoff 7.6 kHz) → 16 kHz ShortArray + pcm_sha256
    // u16le(codes), sha256(bytes), b64(bytes): small pure-Kotlin helpers (JVM 단위시험 대상)
}
```

**반환 JSON(안)** — 텍스트 에코 없음:
```json
{"ok":true,"synth":true,"silent":true,"characters":1,"rate":1.0,"pitch":1.0,
 "engine":"com.google.android.tts","voice":"ko-kr-x-...","locale":"ko-KR","networkRequired":false,
 "wav":{"sampleRateHz":22050,"channels":1,"bits":16,"ms":742,"sha256":"..."},
 "pcm16k":{"samples":11872,"sha256":"..."},
 "frames":{"codeCount":47,"sha256":"...","blobU16leB64":"..."},
 "resample":{"method":"sinc32","fromHz":22050,"toHz":16000},
 "waitedMs":412}
```

### 4.3 테스트 계획
- **순수 JVM JUnit 가능**(Android SDK 불필요): `Wav` 파서(RIFF 청크·fmt/data·14/16/22.05/24/48 kHz·모노/스테레오·8/16bit 합성 바이트), sinc 리샘플 길이·에너지 보존·사인파 주파수 왕복, u16le pack/base64/sha256, `frames_sha256` 검증. `SpeakSynth`의 TTS 경로는 Android 의존이라 `DictationLiveReportTest`처럼 기기/에뮬레이터 몫.
- **기기 스모크(승인 후)**: `synth=true`로 `가` 1회 → 응답 `silent:true`, `frames.codeCount≥1`, 소리 안 남(AudioTrack 미생성·스피커 무음) 확인 → 같은 라벨 `voice` 목록 확인 → 6라벨 배치 → 적재 → SQL 검증.

---

## 5. 프로토 실행 순서 (승인 후에만 — 지금은 설계만)

1. **APK 필요 여부 확인**: 코드 추가이므로 기존 앱(7.14.649.1629)에는 `synth` 파라미터가 없다. OTA는 서명 데이터(뱅크·인덱스·정책 JSON)만 교체하고 코드는 못 넣는다 → 새 브랜치에서 +5줄 + `SpeakSynth.kt` 적용 → APK 빌드 → **사용자 승인 후 설치**(현행 `UpdateManager` 경로 또는 디버그 빌드).
2. **세션 게이트 준비**: 프로토 오케스트레이터는 평소처럼 온로드 + 3단어 스킬 검색으로 `speak` 액션을 연다(우회 없음).
3. **안전 가드**: 호출 파라미터에 `"synth": true`가 없으면 **보내지 않는** assert를 스크립트에 넣는다. (`"synth": true`인데 소리가 나면 즉시 중단.)
4. **1라벨 스모크**: `{"text":"가","language":"ko-KR","rate":1.0,"synth":true}` 1회 → 응답의 `engine/voice/networkRequired=false/wav.sampleRateHz/frames` 확인, WAV 헤더·리샘플 방식 기록. 폰 스피커 소리 없음 확인.
5. **미니 배치(각 6라벨)**: 한국어 6 + 영어 6 → JSONL 작성 → `android_tts_ingest.py` → §3.5 SQL로 0건 위반 확인.
6. **약점 배치 확장(총 50~60라벨)**: §3.6 목록. 필요하면 목소리 2종·rate 1.5 추가.
7. **평가(1차)**: Rank15 기본 DTW(frames)로 `source='android-tts'` 질의 vs eSpeak 갤러리 → strict/equiv top-1·top-5, 쌍 혼동행렬, ㅅ/ㅆ 구분 여부. 결과는 `notes/`에 리포트. F3/trans 보조 피처는 PCM 보존 필요(2차).
8. **정리**: 앱 캐시 `speak-synth/` WAV는 이미 삭제됨; 풀 규칙(프루닝 금지) 준수.

---

## 6. 함정·리스크 체크리스트

- [ ] **같은 합성기로 채점 착시 금지**: `source='android-tts'`는 **검증 질의 전용**; 갤러리·학습 데이터에 섞지 않는다(평가 스크립트에서 `source LIKE 'espeak-%'` 필터 명시).
- [ ] **whisper 아님**: Android TTS는 `mode='normal'`만. `whisper` 라벨·pseudo-whisper로 태깅하지 않는다. 사람 속삭임 0건 한계 명시 유지.
- [ ] **atempo 아님**: `setSpeechRate`는 합성 속도 변화 → `stretch_kind='tts-rate'`. `rate_observed` 없이 atempo로 비교하지 않는다.
- [ ] **WAV 형식 가정 금지**: 표본율·채널·비트는 엔진 재량(22.05k 사례, 16k/24k/44.1k/48k 가능). RIFF 청크를 실제로 파싱하고, 모르는 형식은 `wav_unsupported`로 거부.
- [ ] **리샘플 에일리어스**: 선형보간 금지, Hann-sinc(안티에일리어스 컷오프) 사용. 호스트 FFmpeg 결과와 1~2개 표본 비교.
- [ ] **네트워크 목소리 금지**: `Voice.isNetworkConnectionRequired()` true 제외 → 발화 텍스트의 외부 전송 0, 오프라인 재현성.
- [ ] **`speak` 상태 분리**: 전용 `TextToSpeech` 인스턴스 사용(voice/lang/rate/pitch 전역 상태가 기존 발화를 오염하지 않게).
- [ ] **텍스트 에코 금지**: `SpeakTool` 주석 `:16` 원칙 유지 → 결과 JSON에 `text` 필드 없음. 라벨은 배치 스크립트가 관리.
- [ ] **`synth=true` 강제**: 프로토 스크립트는 `synth != true`인 `speak` 호출을 구조적으로 차단(소리 재생 금지). `SpeakSynth`에는 `speak()` 호출이 존재하지 않음.
- [ ] **스키마 무변경·풀 규칙**: `ALTER TABLE` 없음, `INSERT OR IGNORE`, 100만 건 미만 프루닝·삭제 없음, `noise='clean'` + `"무노이즈"` 위반 0건 확인.
- [ ] **멱등 vs 비결정**: `sha256` 키는 `frames_sha256` 포함 → 같은 합성 재적재는 멱등, 다른 실현은 별도 행(의도).
- [ ] **짧은/무음 오디오**: `RetrySoundCode.sketch`는 512샘플 미만 빈 리스트, 파워 플로어 이하 프레임 스킵 → `too_short`로 보고하고 적재하지 않음.
- [ ] **APK 설치 필요**: 코드 변경은 OTA JSON으로 못 내림. 설치 전 사용자 승인.
- [ ] **원본 불변**: `rank15-public-syllables-v2.bin` SHA `ab14ad06…a1ff`, 다른 `rank15` 자산·프로덕션 코드 무변경(이번 노트 단계에서는 파일 수정 자체 없음).

---

## 7. 읽기 전용 점검 증거

- `wkappbot-sdk` `git fetch origin main` 후 `origin/main = 90a339a1717653a88d3947ae4ef746391b52dcc9` (읽기 전용 `git show origin/main:<path>`만 사용, 워킹트리 변경 0).
- `SpeakTool.kt`: `origin/main:android-appbot/app/src/main/java/kr/kivilab/appbot/SpeakTool.kt` 1-94행 전체 확인.
  - TOOLS/스키마 19-27, `engine()` 39-59(6초 latch 49, 리스너 51-55), `call()` 61-64, `run()` 66-93(검증 68-73, speak 86, 대기 88-89).
- `McpServer.kt:890,929,1212` — `SpeakTool` 스키마 노출/디스패치. `McpActionGateTest.kt:100,153` — `speak` 액션 게이트.
- `AndroidManifest.xml:40-43` — `TTS_SERVICE` `<queries>` 존재. `app/build.gradle.kts:44,48,49` — compileSdk 34 / minSdk 26 / targetSdk 34.
- `DeferredRecognitionQueue.kt:14-70` — `RetrySoundCode`(512/160/128, 8밴드 70..11197 Hz, power floor `FRAME*1e-6`, `sketch(pcm,count)`).
- `experiments/rank15-expansion/rank15_core.py:23-42,86-114` — `sketch()` 동일 산술(512 Hann, hop 160, max 128, floor `N*1e-6`).
- (로컬, 미공개) `experiments/rank15-pool/SCHEMA.md`, `pool_ingest.py` — `tokens` 스키마, `sha_key`/`tags_for`/`insert_rows`/`connect`.
- `main_pool.sqlite` 읽기 전용 스냅샷(2026-12-28 17:24 KST): 총 82,970행, `espeak-wasm` ko 74,620 / `espeak-native` ko 4,770 / `espeak-wasm` en-us 3,580. `pool_meta.schema_version=rank15-pool-v1`.
- (로컬, 미공개) 8차 리포트 `notes/dictation-rank15-r8-f3-scale-report.md` §3.1–3.2 (상위 초성 혼동·종성 난이도), 7차 리포트 §(ㅅ/ㅆ eSpeak normal 바이트 동일 6쌍), 영어 리포트 `notes/dictation-en-study-abroad-report.md` §5 (영어 최소쌍 혼동).
- 웹 근거: Android Developers `TextToSpeech` (`synthesizeToFile(CharSequence, Bundle, File, String)` API 21+, 비동기, `UtteranceProgressListener` 권장, `getVoices/setVoice/setSpeechRate/setPitch`), AOSP `core/java/android/speech/tts/FileSynthesisCallback.java` (44바이트 RIFF/WAVE PCM 헤더 기록, 스피커 재생 없음), StackOverflow 실측 예(22050 Hz mono 16-bit WAV, Google/Samsung 엔진 `.wav`).
