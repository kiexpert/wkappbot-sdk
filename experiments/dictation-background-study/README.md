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
