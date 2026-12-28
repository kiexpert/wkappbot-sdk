# Nine-pass acoustic review scheduling prototype (abstract discrete-event simulation)

Owner idea: run the research sectors in parallel, including capture/basic recognition, quality, spatial inference, and the evidence/reconciliation phases. This model simulates **invented task durations**, immutable abstract observation IDs and invented evidence scores. It is not a real Android performance benchmark, ASR/diarization result, actual retry policy, microphone access, or production integration. No audio or user data are read.

## Dependencies and boundaries

- Capture (not a worker task) admits an immutable raw ID at its specified time. A real implementation would need an existing authorized capture/PCM lifetime and bounded durable queue; the simulation simply keeps a finite raw ID log, not sample arrays. It neither starts a microphone nor promises losslessness with finite memory.
- Pass 1 basic recognition gets its own single worker/ordered publication frontier. Pass 2 quality and geometry can run independently; pass 3 association waits for both. Pass 4 anchor, reflection (each requires association), and weak evidence (requires quality+geometry) can overlap. Pass 5 fusion requires their same-observation evidence; pass 6 language candidate requires fusion plus basic result; pass 7 review requires language. Optional spatial evidence cannot drive capture or block essential publication. The dummy scores do not establish any real confidence or words.
- Only a review in the synthetic interval [.35,.72) selects one scoped branch (anchor/reflection/weak) for pass 8, then pass 9 reconciliation depends on that one retry. Other scores finish at pass 7 or remain unresolved. Candidate versus unresolved is a fixture threshold, never a proposed ASR admission gate. Each observation has at most one retry in this prototype.
- Epoch is a tuple of session, route, calibration and monotonically incremented generation. Reset events process before same-time completion/capture. Older pending/in-flight work becomes stale; late completions consume their original worker slots but cannot publish. A foreign completion ID does not steal a current slot. Historical published results remain historical and never get republished. Basic and candidate-review outputs are individually causal; one optional candidate cannot rush ahead of an earlier incomplete review or delay another basic output.
- Parallel config: 1 essential worker and 3 optional workers; independent capture event source. Serial reference: 1 shared worker (capture separate), basic tasks prioritized at scheduling decisions. At most 2 active optional contexts in both. When full, defer optional context admission while retaining its raw ID; retry admission as capacity returns. No silent dropping of a captured ID. Pending backlog can grow without a real archive capacity; a bounded context count is not proof of bounded total memory.
- On reset, unresolved old-generation processing is marked stale, even if raw was captured; archive log retains the ID. No automatic replay, cross-generation merge or stale output promotion.

## Reproducible synthetic comparison

Invented durations (ms): basic 75, quality 16, geometry 35, association 24, anchor 32, reflection 39, weak 44, fusion 21, language 35, review 12, scoped retry 30/38/45, reconciliation 14. Times below are simulated only; parallel uses more workers than serial and does not establish phone speedup.

| Input fixture | Serial last review finish (ms) | Parallel (ms) | Essential max lag serial→parallel (ms) | Review max lag serial→parallel (ms) |
|---|---:|---:|---:|---:|
| Single strong | 333 | 166 | 75→75 |333→166|
| 20 arrivals every 85 ms |7177|2336|115→75|5562→721|
| 20 arrivals every 50 ms |7177|2340|550→550|6227→1390|
| 16 arrivals every 45 ms, three resets |2043|1083|225→225|1368→408|

In 20-input runs all 20 capture IDs and essential results preserved; equal synthetic review outcomes: 10 candidates, 10 unresolved, 10 pass-7/10 pass-9, 10 scoped retries. Busy parallel backlog peak 11 versus serial 18; active context max 2. Moderate parallel backlog peak 5 versus 18. Parallel isolation preserves the 75 ms essential service time at 85 ms arrival spacing; at 50 ms spacing essential capacity itself is overloaded and the 550 ms delay remains, proving additional optional lanes alone do not fix inference throughput.
Reset fixture retains 16/16 raw IDs, serial 3/parallel 10 stale in-flight completions excluded; parallel 11 review contexts marked stale (serial 12), 9 essential outputs published in both. Results differ because the parallel scheduler finishes one extra review before its epoch changes, not because stale output is allowed. Capture delay is exactly 0 **by event-model design**, not a measurement of real hardware.

Run `python nine_pass_scheduler.py --test` (standard library only). To reproduce aggregate copy the script to a fresh non-Git scratch directory, then `python nine_pass_scheduler.py --run > nine_pass_scheduler_aggregate.json`. No args prints usage; --run in Git refuses. 9/9 deterministic tests including dependency overlap, isolation, scoped retry, causal publication, overload, route/calibration/session resets, foreign completion, duplicate ID and repeatability. Real integration remains gated by actual Fold5 scheduling/backpressure tests, existing authorization and audio handling, privacy, genuine confidence calibration and resource limits; no runtime code changes.
