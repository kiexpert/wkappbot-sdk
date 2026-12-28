package kr.kivilab.appbot.ui

import kr.kivilab.appbot.ui.recognizerdata.Kind
import kr.kivilab.appbot.ui.recognizerdata.Manifest
import kr.kivilab.appbot.ui.recognizerdata.RecognizerDataStore
import org.json.JSONObject
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * The swap/rollback state machine for signed dictation-engine data (Rank15 bank/index + policy),
 * on top of the existing [RecognizerDataStore]. Pure JVM (no Android types) so the whole matrix
 * runs as an ordinary JUnit test against the real store.
 *
 * Order of checks: canonical manifest -> not older than the high-water mark -> engine API gate ->
 * signature/format/hash validation while staging [RecognizerDataStore.stage] -> atomic pointer flip
 * [RecognizerDataStore.activate] (only when idle) -> smoke load + one sample query -> automatic
 * [RecognizerDataStore.rollbackPrevious] back to the previous verified bundle (or the APK-bundled
 * default) when the smoke check fails. Offline or refused: the active/bundled bundle stays untouched.
 */
internal object DictationEngineSwap {
    /** Highest manifest engineApi this APK can consume; a newer manifest needs an APK reinstall. */
    const val ENGINE_API = 1
    /** Upper bound of the DER ECDSA P-256 manifest signature accepted by ManifestTrust. */
    const val SIGNATURE_CAP = 144
    private const val BANK_CAP = 12L + 4770L * 264L
    /** A fixed valid Rank15 sequence (26 codes, five distinct 3-bit bands each) for legacy bundles without a signed smoke section. */
    private val DEFAULT_PROBE = intArrayOf(1260, 1260, 1372, 1372, 1372, 1260, 1253, 1305, 675, 4378, 4381, 797, 797,
        797, 797, 741, 797, 797, 797, 797, 797, 797, 797, 797, 741, 741)

    fun result(outcome: String, version: Long?, reason: String): JSONObject =
        JSONObject().put("outcome", outcome).put("version", version ?: JSONObject.NULL).put("reason", reason)

    /**
     * Apply one signed release. [openEntry] streams the payload of one entry of the named version
     * (HTTP on the device, a byte array in tests). Returns the same shape as the JS core check.
     */
    fun apply(
        store: RecognizerDataStore,
        manifestBytes: ByteArray,
        signature: ByteArray,
        smoke: (Rank15PublicCandidateBundle, Rank15EnginePolicy?) -> Boolean = ::defaultSmoke,
        openEntry: (version: Long, kind: Kind) -> InputStream,
    ): JSONObject {
        val manifest = try {
            Manifest.parse(manifestBytes)
        } catch (_: Exception) {
            return result("refused", null, "manifest is not the canonical signed format")
        }
        val ver = manifest.version
        val state = store.current()
        if (ver <= state.highest) return result("uptodate", ver, "store high-water ${state.highest} is not older than $ver")
        if (manifest.engineApi > ENGINE_API)
            return result("skipped", ver, "needs engine API ${manifest.engineApi}, this APK has $ENGINE_API: update the APK")
        if (manifest.entries.none { it.kind == Kind.RANK15_BANK } || manifest.entries.none { it.kind == Kind.RANK15_INDEX })
            return result("refused", ver, "manifest does not describe a Rank15 engine bundle")
        if (signature.isEmpty() || signature.size > SIGNATURE_CAP)
            return result("refused", ver, "signature is missing or oversized")
        if (!store.idle()) return result("deferred", ver, "engine data is in use; retry when idle")

        // stage() verifies the manifest signature, every entry size/sha256, the closed formats and the bundle;
        // it writes a private temp dir and atomic-renames it to v<ver>. Nothing active changes here.
        val staged = store.stage(manifest, signature) { kind -> openEntry(ver, kind) }
        if (!store.idle()) return result("deferred", ver, "engine data became busy after staging v$ver; retry when idle")
        // Also try activate when stage refused: an earlier run may have staged exactly this signed manifest
        // and then deferred (the directory verifies against manifest+sig, so a bad payload still fails here).
        val activated = store.activate(manifest, signature)
        if (!activated.confirmed) {
            val why = if (staged.confirmed) "activate was refused" else "manifest, signature, payload, format or bundle was refused"
            return result("refused", ver, why)
        }

        val smokeOk = try {
            store.acquire().use { lease -> smokeLease(lease, smoke) }
        } catch (_: Exception) {
            false
        }
        if (smokeOk) return result("switched", ver, "now running dictation engine data v$ver")

        val rollback = store.rollbackPrevious()
        return if (rollback.confirmed)
            result("rolled_back", ver, "smoke check failed; restored the previous verified bundle or the APK-bundled default")
        else
            result("rollback_unconfirmed", ver, "smoke check failed and rollback was not confirmed (${rollback.name})")
    }

    /** Re-verifies the active bundle and runs the policy smoke query on a leased snapshot (read-only). */
    internal fun smokeLease(lease: RecognizerDataStore.Lease,
                            smoke: (Rank15PublicCandidateBundle, Rank15EnginePolicy?) -> Boolean): Boolean {
        val bankEntry = lease.descriptor(Kind.RANK15_BANK) ?: return false
        val bankFile = lease.file(Kind.RANK15_BANK) ?: return false
        if (bankEntry.size !in 12..BANK_CAP) return false
        val bundle = SignedRankReviewPolicy { null }.load(bankEntry, bankFile) ?: return false
        val policyEntry = lease.descriptor(Kind.RANK15_POLICY)
        val policyFile = lease.file(Kind.RANK15_POLICY)
        val policy = if (policyEntry == null) null else {
            if (policyFile == null || !Files.isRegularFile(policyFile, NOFOLLOW_LINKS)) return false
            val bytes = Files.readAllBytes(policyFile)
            if (bytes.size.toLong() != policyEntry.size) return false
            Rank15EnginePolicy.parse(bytes) ?: return false
        }
        return smoke(bundle, policy)
    }

    /** Signed policy smoke when present; a legacy bank-only bundle still reloads and answers one query. */
    internal fun defaultSmoke(bundle: Rank15PublicCandidateBundle, policy: Rank15EnginePolicy?): Boolean {
        if (policy != null) return policy.smokePasses(bundle)
        if (bundle.labelCount != 619 || bundle.observationCount != 4770) return false
        val probe = bundle.reviewAlignedSequence(DEFAULT_PROBE.copyOf())
        return probe.status == Rank15CandidateSearch.Status.CANDIDATE_ONLY ||
            probe.status == Rank15CandidateSearch.Status.SHORTLIST_OVERFLOW
    }
}
