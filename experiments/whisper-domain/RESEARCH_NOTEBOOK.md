# 속삭속기 공개 연구노트 | Whisper Shorthand Research Notebook

**Research in progress / 연구 진행 중.** WKAppBot explores local speech and whisper input as a lightweight bridge to applications and intelligent agents. The aim is to preserve uncertain speech evidence, make transcription responsive, and let the agent review context rather than pretend every acoustic guess is correct.

속삭속기는 음향에서 글자·후보를 빠르게 만들고, 앱봇의 접근성 및 입력 인터페이스와 연결하는 연구입니다. 로컬 음성 인식, 부분 검색, 자소/음절 후보, 잡음·다중화자·속도·신뢰도 분석을 단계적으로 검증합니다. 연구 결과와 제품 배포는 독립적으로 기록하며, 새로운 연구 코드가 전부 실기 기능으로 작동한다는 의미가 아닙니다.

## Start here / 누구나 따라 할 수 있는 연구

- [Research plan / 연구개발 계획 (R1–R7)](RESEARCH_PLAN.md)
- [Versioned experimental journal / 버전 관리 연구일지](RESEARCH_JOURNAL.md)
- [Research code and scope / 연구 코드](README.md)
- [AppBot Android dictation skill](../../skills/wkappbot-sdk/appbot-android-dictation.skill.json): `wkappbot skill read appbot-android-dictation`
- [Reproduction and unit CI](../../.github/workflows/tempo-pattern-search.yml)
- [Android releases](https://github.com/kiexpert/wkappbot-sdk/releases): real signed package and device verification are separate milestones.
- Latest journal entries (2026-12-29~30): WK-Hush 1024, 1,024-track fan-out, syllable t₀ `--phase0`, `--tempo-adapt`, `--hint-calib`, physical whisper synthesiser v1–v4 → **v2.1 human FLEURS residual calibration**, 6-model STT check & v5 locus transition, audio-token A/B & `--ortho`, **Band 0-excluded similarity search A/B**, synthetic token harvest, 3-tier read-only join / multi-answer spec, and the [prior-art novelty check](RESEARCH_JOURNAL.md), plus the [Gaps checklist](RESEARCH_JOURNAL.md).

## Evidence map / 실측 결과

| Area | Reproducible study | Finding and boundary |
| --- | --- | --- |
| R1/R4/R5 WK-Hush 1024 C++20 tracker | [wk-shorthand-cpp](../wk-shorthand-cpp/README.md), [journal](RESEARCH_JOURNAL.md) | Host x86_64 only: 972/972 parity, 3,600 s stream 3,116× realtime, 1,024-track fan-out 6,048× (peak RSS 151.6 MB, 0 heap allocs), syllable t₀ `--phase0` ≈2,300× with FFT count = accepted syllables. Synthetic inputs; not human accuracy or phone realtime integration. |
| R4 audio token A/B & `--ortho` | [journal 2026-12-30](RESEARCH_JOURNAL.md) | Top-3 reduction rejected (ㅏ/ㅓ 97.2→2.8% on 74-syllable × 3-seed × 11-condition synthetic v2 clips); keep 8-band Top-5 + optional ortho 5-bit (coda 2b, hell 1b, voice 2b; MI 2.92→3.64 bit). Host synthetic proxy; 0 dB agreement drops 85.6→50.0%. |
| R1 physical whisper synthesiser | [wkhush-phys-whisper-synth](../wkhush-phys-whisper-synth/README.md), [journal](RESEARCH_JOURNAL.md) | Deterministic stdlib source-filter proxy: 11,172 Hangul, priority-weighted, 16 confusion groups, 7 speaker profiles (v2 merged); v3/v4 open PRs add ㅐ/ㅔ, coda 4-class, factorized weights, 5 demographic clusters and wall loss. Synthetic proxy only, not human WER. |
| R1/R2 human read-speech residual calibration | [journal 2026-12-30](RESEARCH_JOURNAL.md) | Google FLEURS `ko_kr` 24 read sentences (CC-BY-4.0, 12M/12F): v2 overfit on 18-item Edge-TTS (2,269.4→2,526.7 dB², +11.3%); v2.1 (F0 floor −0.5 st, female 210 Hz, H1/H2 1.35/1.1, F6 5.5 kHz, release 90 ms) 2,297.4 dB² (−9.1% vs v2, 23/24 improved; +1.2% vs base); +wall-loss 0.4 2,153.5 (−5.1% vs base). Human read speech only; not whisper WER. |
| R1 general STT cross-check & v5 | [journal 2026-12-30](RESEARCH_JOURNAL.md) | 6 STT models on v3 synthetic clips: best word exact 16.7% (Whisper turbo), pure_whisper 0% vs natural Edge-TTS 75–100%. v5 locus transition: faster-whisper small empty 78→49%, word jCER 0.902→0.745; turbo word exact 11.1→0%, sherpa jCER 0.781→0.964 worse. Synthetic only. |
| R1 Band 0-excluded similarity search | [journal 2026-12-30](RESEARCH_JOURNAL.md) | `B2_drop7_rank` (drop Band 0, re-rank remaining 7 subbands): eSpeak pool whisper→voiced top1 3.09→21.28%, top5 11.72→49.55%, recall@24 26.70→70.89%; whisper speed=2 top1 0.94→10.97%; voiced→voiced no regression (top1 51.52→63.62). distance=0 collision groups unchanged (308 / 632 labels), top-1 tie 17.3→26.5%; storage +14.49 MiB (derived column + partial index). Synthetic only; human voiced↔whisper cross not measured. |
| R1 synthetic batch token harvest | [journal 2026-12-30](RESEARCH_JOURNAL.md) | 10,360 clips in 25.3 s: 74 syllables × 135 conditions + seed repeats; 8,170 unique Rank15 tokens, 8,169 new vs main_pool (99.99%); 675 collision groups (max 12), clean reference only homophones; condition-change Levenshtein 0.75–0.80; ortho coda/hell/voice 69.89/98.39/69.49% (clean ref 95.7/100/100). Synthetic proxy, verified_hits=0. |
| R4/R5 Rank15 search, ordering, multi-answer & 3-tier join review | [journal 2026-12-30](RESEARCH_JOURNAL.md) | Read-only: speed=2 coarse recall@24 77.29% (22.7% missed); multi-answer groups 3,730 (7.37%, max 6), 22.33% of gallery queries distance=0 ties; #1678 confirmed-pair filter masks alternative answers after a first confirmed hit. 3-tier read-only ATTACH join spec (official / exp_<agent> / local_owner + error_notebook), ordering accuracy ASC → tier_weight DESC → verified_hits DESC, anti-first-mover. Design only. |
| Prior-art / novelty check (4 axes) | [journal §Novelty](RESEARCH_JOURNAL.md) | Components exist (Haitsma & Kalker 2002; Wang 2003; Itoh et al. 2001; Vestman et al. 2018; Klatt 1980; Cotescu et al. 2020; Bello et al. 2004/2005; McGraw et al. 2016; Mangu et al. 2000; SQLite ATTACH mode=ro docs); the combined on-device, non-neural, deterministic 4-axis pipeline was not found within search scope. No "world first" claim. |
| R1 rank15 observation pool | [rank15-pool](../rank15-pool/README.md) | Release `rank15-main-pool-v1-20261230`: 114,575 rows (gzip 28,335,015 B), 99.77% synthetic + 260 Google FLEURS CC-BY-4.0 derived sketches (0.23%), no raw audio. |
| R1 compact pronunciation features | [Six-tempo contrast audit](../pronunciation-tts/contrast-audit/README.md) | 11,172 synthetic syllables, 66,987 valid feature views. Similar spellings remain unresolved; not human recognition accuracy. |
| R1/R3 noise-tolerant candidates | [PCEN/partial-DTW retrieval](noisy-partial-retrieval/README.md) | Real Korean normal-reading sentence classes, different recordings; at -5 dB top5 3→6/11, top1 1→2/11. Noisy positives not safe to accept. |
| R3/R5 domestic noise | [Kitchen noise analogue](kitchen-noise-pilot/README.md) | 40 actual decodes, fixed Wiener worsened both speech CER and target-absent text. No claim of Pickle comparative performance. |
| R2 actual whisper baseline | [Independent public whisper evaluation](INDEPENDENT-WHISPER.md), [VAD review](vad-review/README.md) | Limited English sources; aggressive VAD can lose quiet words. Korean human whisper evidence still missing. |
| R2/R5 Korean speed | [Ordinary Korean](korean-ordinary-confidence/README.md) and [1.5/2x speed stress](korean-ordinary-confidence/FAST-SPEED.md) | 8 real read-speech clips, beam5 CER 12.47→16.21→26.68%, same clips; no universal slowdown. |
| R2 clear read speech | [News-script analogue](news-read-pilot/README.md) | Volunteer Korean reading, new 8 recordings, 11.31%/19.71% CER at 1x/1.5x beam5. Not a professional anchor evaluation. |
| R2/R4 technical and mixed speech | [Technical talk](technical-talk-coverage/README.md), [Korean-English mixed](hike-mixed-pilot/README.md) | English technical captions agreement 129/137 words, not human-verified WER. Mixed-language gain dominated by one severe repetition outlier. |
| R2/R5 video-like speech | [Three technical videos](technical-multi-video/README.md), [native host proof](native-host-speech/README.md), [Korean media sources](korean-media-source-survey/README.md) | 154.52s English technical captions 90.87% / 90.38% at 1x/1.5x beam5; exact small-Q5_1 fixed-ko host on Korean CER6.41/11.54/17.95%, but English control lag RTF5.22. Not a YouTube stream or phone test. |
| R2/R5 native language controls | [Matched fixed-KO/EN/AUTO JNI experiment](native-host-speech/language-review/README.md) | 30 rows, 36 lexical endpoints. Same-talk English holdout caption edits 41→3/43 with EN/AUTO. Always-auto Korean host compute 2–4×; no global language switch. |
| R2/R5 bounded early language evidence | [192/1500-frame LID pilot](native-host-speech/early-lid-sector/README.md) | 17 conditions, 13 paired LID calls, median 6.493→.876s; 18 native decodes; conservative gate still misses English. No deployed routing. |
| R3 anonymous stream continuity | [Actual overlap links](../anonymous-speaker-study/overlap-links/README.md) | 8/8 two-source links correct, baseline also 8/8; single-source false two-output links 2/4. No production speaker provider. |
| R2/R5 optional 2nd prefix | [Second prefix test](native-host-speech/second-prefix-sector/README.md) | 19 conditions; pure fresh coverage3/4→4/4, prior English abstention unchanged, overlapping bilingual input confidently mischaracterized as one language. Not deployed. |
| R3 source-count / independent VAD | [Source count](../anonymous-speaker-study/source-count-review/README.md), [per-output speech activity](../anonymous-speaker-study/source-vad-review/README.md) | No dev-valid count rule; same-panel VAD diagnostic retained6/6 two-source links, false3/9→1/9. No production track provider. |
| R3 distinct-corpus fixed activity gate | [FLEURS/PD clatter independent-corpus test](../anonymous-speaker-study/source-vad-independent/README.md) | Actual two-source link10/12 retained; false1/12→0/12, no person-level independence or source-count proof. |
| R3 real anonymous activity provider | [Primary-source provider survey](diarization-provider-review/README.md) | NVIDIA native 8-slot candidate, smaller segmentation comparator; no handset/Korean whisper execution or source separation claim. |
| R3 source-token association contract | [Bounded time-aligned activity association](diarization-provider-review/association/README.md) | 17 deterministic synthetic interface tests; current ASR lacks token timestamp provenance, no attribution or product activation. |
| R3 accepted-sample provenance | [Actual-count interval contract](diarization-provider-review/accepted-sample-interval/README.md) | 10 deterministic tests, actual read-count/lead/tail/gap semantics; not hardware timestamps or per-token/source attribution. |
| R3 native estimated token interval | [Pinned Whisper timing API review](diarization-provider-review/token-timing/README.md) | 31 synthetic validity checks against exact header; inferred/interpolated estimates are not speaker-eligible. |
| R4 confidence | [Word score calibration](word-confidence/README.md), [Cross-engine consensus](cross-engine-consensus/README.md) | High score or two-engine agreement does not guarantee correctness. |
| R4 adaptive review | [Correction alternatives](review-correction-alternatives/README.md) | Explicitly reviewed revisions only, 24 synthetic assertions; no automatic learned pronunciation or new storage. |

## UI contracts / 제품 표시 설계

- [Concurrent actual stages](dictation-ui-contracts/DICTATION-PROCESSING-STAGES.md): independent evidence, one stable row, no fabricated work.
- [Anonymous source aliases and clock/color/shadow](dictation-ui-contracts/DICTATION-SOURCE-PSEUDONYMS.md): real source keys only, 12 sectors when direction is corroborated, accessible palette and no background fill. Current mono has no such source proof.

## Product and workflow references / 사용자 경험 참고

- [Pickle official help](https://www.pickle.com/help/start/what-is-pickle): unified text/voice/calls and actual cloud browser and call task workflow. No public noise-performance benchmark or physical-device execution evidence established.
- [JoCoding practical automation guide](https://jocoding.net/macbookguyver/enjoycouple/): always-available remote task environment, verification of results, recurring and event-triggered work, drafts for human review. Reference for workflow design, not copied prompts or training audio.

The local-first hypothesis is a device-connected speech-to-text and accessibility loop with explicit action authorization, tested continuation and fast visible feedback. Benchmark with controlled noise, actual device latency/omissions and authorized tasks; no superiority or unattended external calling claims.

## How to reproduce / 재현 방법

Each linked study states source license, exact input/model revision and hashes, measured conditions, denominators, limitations and offline test commands. Some need separately authorized public assets (not bundled). The aggregate-only reports do not store private speech, original transcripts, or person-identifying acoustic features. CI tests check the available source and stored aggregate contracts; they are not equivalent to rerunning ASR on a device.

Compare methods on identical licensed inputs with held-out examples, document negative controls and counterexamples, and distinguish source, build, signed APK, publication, install, runtime and real-world accuracy. Use the issue or PR discussion for a reproducibility question, not to post private utterances. No claim of state-of-the-art, speaker independence, or broad human whisper accuracy is made.

**Useful next studies:** authorized Korean whisper references; speed and noise robustness under separate sources; on-device latency/energy; explicit uncertain alternatives and user-reviewed aligned acoustic evidence. Contributions should specify a hypothesis, tests, objective measures and cases that could disprove it.

> This is a working notebook, not a posted paper or performance guarantee. / 공개 연구노트이며 정식 투고 논문 또는 제품 성능 보증이 아닙니다.
