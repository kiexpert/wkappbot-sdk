# 분리 후보별 고정 VAD — 별도 한국어 말뭉치 검증

**MEASURED / independent corpus / review-only.** 앞선 [Zeroth VAD 진단](../source-vad-review/README.md)의 고정 기준 p≥.5, 동시에 활성된 frame≥10%, 연속 5×32ms=160ms를 수정 없이 다른 실제 한국어 녹음에 적용. 참조 소스 개수는 혼합 실험 채점에만 사용. 화자 위치, 실명, 개인 음향 지문, 실제 두 화자 승인, 자동 제거/기본 실행은 하지 않는다.

사전등록 `40adc591cb94ba19d4846cc9d49df95fdc818993`; 첫 실행은 모델 호출 전 CSV 인용부호 파싱 문제로 중지. `d407b98`에서 기존 fixture 선택 코드와 동일하게 QUOTE_NONE 수정 후 동일 조건 실행. [Google FLEURS Korean test](https://huggingface.co/datasets/google/fleurs), CC BY4.0, revision `70bb2e84b976b7e960aa89f1c648e09c59f894dd`, archive 및 TSV SHA 고정. 기존 일반 FLEURS 8 + kitchen 4 sentence IDs와 해당 원본 인코딩 hashes 제외, seed `wk-fleurs-source-vad-holdout-1` + NUL, 새 distinct sentence ID 및 raw byte hash 8개 선택. 이전 익명 source-count/overlap 검증은 Zeroth이고 이 자료는 별도 corpus다. FLEURS에서 사람별 식별 그룹은 확인할 수 없으므로 개인 수준 speaker-disjoint라고 주장하지 않는다. Corpus 내 동일 발화자 가능, 모델 학습 제외 미확인.

원본 첫4.5초씩 실제 Korean normal read-speech 두 건 4쌍, 서로 RMS 동등화 후 equal, 약한 −12dB/−18dB two-source 또는 single, noise-only, silence. Noise-only는 [Kitchen tidy up](https://commons.wikimedia.org/wiki/File:Kitchen_tidy_up.ogg) Starlite/PDSounds 2008 public-domain dedication, 57.16s mono 원본, SHA `cce0ec794ef6acc376ded3052db5df3bcfb79024e2c5e49522c7c73a7fab159b`, 실제 그릇 정리 환경음, incidental speech 여부 별도 전사 미확인. 기존 faucet와 다른 noise source, 8/18/28/38초부터 4.5초 비중복 구간. 원본/혼합/분리 결과는 메모리만 사용. No raw transcript/audio/IDs persisted.

ConvTasNet 16k와 Silero VAD v6 ONNX exact hashes는 기존 실험과 동일, ONNX Runtime1.32.0 CPU2/1 threads, NumPy2.5.5. 두 3초 창, 1.5초 hop; unchanged linker 기준과 오직 고정 independent-per-output VAD gate를 비교. 공통 amplitude gain, 512-sample block/64 context/zero hidden state, each window 93 complete frames. 추가 grid, 재학습, 사후 기준 선택 없음. 확률 외부 보정 없음.

| 조건 | 기존 linker | 고정 VAD gate |
|---|---:|---:|
| equal two-source | 4/4 | 4/4 |
| −12dB weak two-source | 4/4 | 4/4 |
| −18dB weak two-source | 2/4 | 2/4 |
| single | 0/4 | 0/4 |
| clatter only | 1/4 | 0/4 |
| silence | 0/4 | 0/4 |

Actual two-source link coverage 10/12→10/12; negative false links1/12→0/12. −18dB 약한 2개 사례는 이전 단계부터 놓쳤으며 VAD가 복원하지 못한다. 이번 single 모두 baseline부터 abstain, 이전 Zeroth single false1/3가 남았던 문제를 해결했다고 주장하지 않는다. 비교적 쉬운 짝의 자연 read-speech/controlled mix이며 실제 겹친 대화, 속삭임, 이동 버스나 Fold5 검증이 아니다. 다른 corpus에서 noise review 근거가 한 번 재현되었으나 sample 규모와 단일 음성 오탐 이력 때문에 실제 다중 소스 공급자 또는 기본 활성화는 미승인. 원래 소리/기존 후보를 보존하고 unknown 유지.

48 실제 separator windows, 96 VAD 호출; host separator29.619s, VAD 합계0.839s (공통 gain/frame 집계 포함), window audio 합계144초, 첫3초 관측 필요. ASR/CER·전력·폰 지연 미측정. 연구 소스와 집계만.

재현: `python evaluate.py --tsv <pinned-fleurs-test.tsv> --archive <pinned-fleurs-test.tar.gz> --noise <pinned-clatter.ogg> --model <pinned-separator.onnx> --vad <pinned-silero-v6.onnx> --output report.json`; `python test_independent.py`는 저장 결과 및 고정 규칙만 검사, 모델을 실행하지 않는다.
