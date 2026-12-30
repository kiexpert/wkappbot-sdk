# Rank15 local writer transient BEGIN lock regression (r1947+, V2)
Exact upstream 1d32c3f489e40f7644124f1facaa9a9d7c99a04c; writer preimage 60c3731d5594030c46a57fb89577104864c46712. Candidate a8e62f2ed3e1729ff318c8db4ad98ecc3e5d6b45. This V2 supersedes V1 and its unsafe postcommit ambiguity test.

Actual Android Owner calls Rank15LocalCaptureOutput -> Rank15LocalCandidateWriter.offer. Before patch any transient lock thrown from append escapes worker loop, sets ERROR, revokes route, drains queued observations until new capture. Same DB schema; no private device reads, raw storage, network, or label/hit changes.

Patch retries only SQLiteDatabaseLockedException thrown by beginTransactionNonExclusive before any SQL body, at most 3 attempts with 20/40ms worker-only delays. Recheck current route before each and within transaction; if logical transaction is active rethrow. Exhaustion counts one dropped observation and keeps READY. Any body, COMMIT or ROLLBACK exception remains fail closed. In particular never infer native transaction cleanliness from Android logical inTransaction after end failure: AOSP SQLiteSession.endTransactionUnchecked pops mTransactionStack before native COMMIT/ROLLBACK and releases connection in finally. Reference https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/database/sqlite/SQLiteSession.java . Hash arrays wiped on failed begin/end. Existing duplicate validation retained; no ambiguous commit retry. Platform SQLite waits unchanged and capture/UI never wait.

## Executed proof
Actual latest Kotlin writer and exact current schema compiled Kotlin2.0.21. Host-only narrow Android boundary implements real SQLite JDBC3.46.1.0; real busy/locked mapped Android-named exception. Existing v2 schema initialized by exact production code; bootstrap/migration unreachable stubs. SQLite shim pops logical flag before native end to match important AOSP failure behavior. 
1. Baseline independent EXCLUSIVE transaction reproduces writer ERROR.
2. Actual BEGIN lock exhaustion drops one row, READY.
3. Next authorized row commits, exact duplicate event ignored.
4. Actual transient lock releases during bounded retry, same event commits.
5. Stop/revoke under actual lock; only two prior authorized rows, integrity ok.
6. Separate writer: independent SHARED reader permits BEGIN IMMEDIATE and INSERT, blocks actual native COMMIT SQLITE_BUSY. Logical inTransaction false in shim; writer ERROR, exactly one BEGIN, no retry or new later row accepted. Connection close rolls back uncommitted fixture row; final two authorized rows, integrity ok.
No full Android APK/device test; AOSP behavior source reviewed, host fault is real SQLite but shim not actual framework. No remote writes.

## Reproduce from the source checkout
Set JARS to the local Kotlin2.0.21 compiler/stdlib/daemon/script runtime, coroutines1.6.4, trove4j1.0.20200330, annotations13.0, SQLite JDBC3.46.1.0 and slf4j-api2.0.16 classpath. Run the adjacent `run-host.sh` with this environment from the patched checkout. It extracts the exact preimage with read-only Git, compiles base and candidate separately, and runs both with the real host SQLite contention fixture. Temporary outputs are removed. No phone files, audio, or user input are used.
