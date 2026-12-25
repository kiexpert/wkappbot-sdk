# Foreground shorthand / background review research prototype

Separate local experiment; no production or device modification. Existing authorized synthetic/public audio fixtures only. No raw audio, text transcripts, source path or persistent identity in reports. No new speech or noise generation. Existing v3 pipeline at 4324be86, exact pinned dependency roots. This is not a streaming microphone measurement.

## Actual host stage timing
38 actual finished-file segments (24 synthetic ordinary, 12 synthetic whisper, 2 public human fixtures, half synthetic edited with existing CC0 ambient noise). Previously verified public fixture hashes; optional pinned local Korean Zipformer review. Cold setup separated from warm per-segment timing. One ordinary and one whisper warm-up before timing. Stage work measured independently; actual complete Pipeline.process separately on same file. Times are not additive or mobile performance.

| Stage | p50 ms | p95 ms | n |
|---|---:|---:|---:|
| Input read + foreground legacy raw shorthand | 2.593 | 10.855 | 38 |
| Features | 9.513 | 25.659 | 37 |
| Compact projection | 0.164 | 1.468 | 37 |
| Candidate search and rank intervals | 1.024 | 4.758 | 37 |
| Optional ASR review | 60.795 | 99.821 | 37 |
| Actual whole v3 packet | 70.273 | 126.510 | 38 |

Max raw ready 148.889 ms includes an existing longer public utterance, not latency from audio capture. Cold dependency pin/import 2673.902 ms; model initialization 6913.553 ms; ordinary+whisper template bank/router initialization 37870.814 ms. 24 ASR review, 13 empty, 1 language-unverified; accepted 0. No recognition accuracy claim. Detailed overall/mode aggregate in latency-report.json. The archived measurements above were obtained before final import hardening and are retained as historical evidence, not a fresh hardened benchmark. The current benchmark accepts only hardened pipeline_v3.py SHA256 5d016d283f18daa8802856cf9ca648f76ca288ec0e9d3527af2136e6faf9267f plus the exact committed dependency and approved-reference pin manifests; it executes a verified byte snapshot, not the caller path. Historical implementations are rejected. Reproduce: python latency_study.py --help and supply explicit authorized asset/model/dependency paths; output aggregate only. Run python test_latency_pins.py ../wk-dictation-v3-prototype to exercise positive loading and altered metadata rejection against the exact local prototype. New timings have not been measured after this wrapper change.

## Pure-event scheduling
Run python test_review_scheduler.py. Deterministic capacity16/worker4 simulation. The foreground raw-ticket result is always returned immediately (logical time), worker capacity bounded over pending+inflight. If full, caller gets unchanged DEFERRED_UNRESOLVED and must retain it in its own recoverable ledger. Retry does not change raw or arrival; Each dispatch returns an immutable running entry with a monotonically increasing per-scheduler attempt epoch. Completion/failure must match that exact active entry; old callbacks after failure/retry, mismatched callbacks and duplicate completions are rejected without removing newer work. The epoch is local to this scheduler lifetime; durable restart handling remains a caller concern. Higher-priority pending tickets run first, ties FIFO; deferred caller refill sorts by priority. No identity, automatic acceptance or hard deletion. 100-ticket burst: raw at arrival100/100, initially deferred84, failed once/retried6, all100 review-only eventually, max occupied16, accepted0. Simulated makespan2180ms uses hypothetical 40–120ms service times, NOT a measured real scheduler or latency estimate. No actual threads, storage durability, indefinite stream starvation guarantees, Android runtime or capture tested. Real integration must keep raw output nonblocking and store unresolved retry state independently of bounded worker memory; queue pressure must surface rather than drop.

## Actual asynchronous host comparison

The separate async_host_study.py runs the exact hardened v3 with the reviewed Korean ASR and reference banks. It replays 39 existing synthetic finished files, 13 each ordinary, pitch-preserving fast and synthetic whisper variants, at a deliberately overloaded 5ms offered-arrival interval. No new audio, audio copying, live capture or persisted ASR text. The same source and reference inputs are used across three warm runs in fixed order, and all review output indicators and text are compared in memory, then discarded.

| Warm path | Foreground p50 / p95 / p99 ms | Review p95 ms | Completed |
|---|---:|---:|---:|
| Serial | 4466.1 / 7381.4 / 7648.5 | 7532.7 | 39 |
| Actual one background worker | 30.6 / 47.2 / 50.2 | 10336.5 | 39 |
| Background + intentional failure | 14.0 / 102.3 / 105.3 | 3634.5 | 39 |

Queue plus active bounded to four; 35 arrivals deferred and all requeued. Fault run requeues 36 including one worker retry, rejects one stale attempt callback, and preserves foreground order. All runs completed 39 with exact review output parity, 31 REVIEW_ONLY ASR and 8 EMPTY, no dropped/unresolved at end, no accepted output. Cold setup 59.6s. The foreground p95 improved on this host overloaded replay, but normal asynchronous review completion p95 worsened. The fault run's faster completion demonstrates timing variability, not an advantage of failure; no statistical claim from these single ordered runs. Future tests should randomize order, repeat under sustained capture-rate load, and assess host/thread contention and Fold5 independently. Deferred ledger is in memory and references existing input files; there is no crash/restart durability or infinite stream protection. This is a prototype only.

Reproduce with python async_host_study.py --help and explicit existing authorized asset paths. Aggregate evidence in async-host-report.json.

## Two independent worker contexts, counterbalanced repeat

async_worker_scaling.py runs the same 39 synthetic fixtures, 5ms offered spacing and total occupied capacity four, in ABBA order (1/2/2/1 worker). Each worker has its own recognizer, bank and mutable router, with one dedicated executor at a time. Both contexts remain resident in all warm runs. No sharing mutable recognizer/router; one-worker timing therefore does not measure one-context memory alone. All four runs preserve foreground order, capacity and actual ASR text/status parity, complete all 39, and report 35 deferred arrivals recovered, no loss/unresolved/acceptance.

| Workers | Raw p95 ms | Review p95 ms | Throughput segments/sec |
|---|---:|---:|---:|
| 1 | 70.829 | 3551.542 | 10.121 |
| 2 | 113.708 | 2355.004 | 14.296 |
| 2 | 173.347 | 2749.672 | 12.579 |
| 1 | 145.359 | 3790.978 | 9.450 |

Two contexts improve mean run throughput by about 37%, and mean review p95 by 30.5%, but raw p95 worsens on average by 32.8%. This is a small repeated host experiment, not statistical proof of generalization. The second context adds about 115MiB process RSS during sequential cold initialization (261936 to 379916 KiB), and 33.6s setup, on top of the first context's 38.9s. Detailed p50/p95/p99 and peak memory in async-scaling-report.json. This argues against unconditionally enabling another full worker on a phone; resource and foreground budget must be measured first. No product modification, no live capture, no new or copied audio, no transcript persisted. Run python test_async_contexts.py for asset-free thread exclusivity/failure-retry/stale-attempt parity regression.

The current benchmark loader validates canonical paths and all synthetic waveform digests, binds normal/fast assets to the approved six-tempo DB source/fast hashes, and binds whisper assets to the approved manifest. It rejects duplicate review contexts. The fixture workspace must remain immutable during each run. Historical timings are unchanged and were collected before this stronger provenance check; do not relabel them as measurements of the new loader. Asset-free provenance regression: python test_fixture_provenance.py.
