# Exact original Kotlin rank15 parity
This workflow independently verifies the existing SDK rank15 producer, not a new
feature or a change to the production path. It copies the untouched complete
`DeferredRecognitionQueue.kt` from the repository, checks its SHA256 against the
known r1456 source, and compiles that exact JDK-only file with the SDK's Kotlin JVM
2.0.20 / Gradle 8.9 / Java17 toolchain. No Android app is built or changed.
A changed source hash aborts until deliberately reviewed.

A minimal JVM stdin/stdout binary harness reads a bounded sample count and PCM16LE
synthetic bytes, calls the actual `RetrySoundCode.sketch`, sends the unchanged
rank15 sequence as uint16LE, and wipes its borrowed actual PCM array. The Python
test driver checks every byte against the existing source port on the very same
PCM (not different regenerated samples). It first checks five synthetic fixtures,
then both machine voices and all five rates for 12 existing syllables
(120 references) and all 264 appended ID syllables (2,640 references). Actual
native sequence output is stored, never the raw PCM. A mismatch fails the job; no
passing artifact is emitted from that run. The complete new native database has
the same schema as the earlier source-port subset candidate DB. The report contains
hashes, toolchain, row/fixture/frame counts, and scope. Compare base/derived PCM hash
lineage before equating separately-run source-port and native databases.

The old-label probes are freshly synthesized, not historical PCM from another run.
Every reference remains SYNTHETIC_ONLY, auto_accept=0, with no human/ASR accuracy
or phoneme alignment claim. Current live app does not emit rank15 by default.

Local Python structural tests are not Kotlin parity, TTS, or recognition tests.
The actual scoped workflow must run successfully before claiming native parity.
