package kr.kivilab.appbot.ui

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Optional offline review bank. Deliberately not connected to the live capture path. */
internal object Rank15PublicCandidateAssets {
    suspend fun load(context: Context, approvedDataOverlay: Boolean = false): Rank15PublicCandidateBundle? = withContext(Dispatchers.IO) {
        if (approvedDataOverlay) return@withContext AndroidRecognizerData.loadRankReview(context, explicitReviewApproved = true)
        try {
            Rank15PublicCandidateBundle.load(context.assets.open(Rank15PublicCandidateBundle.ASSET_PATH))
        } catch (interrupted: java.nio.channels.ClosedByInterruptException) { throw interrupted }
        catch (interrupted: java.nio.channels.FileLockInterruptionException) { throw interrupted }
        catch (interrupted: java.io.InterruptedIOException) { throw interrupted }
        catch (_: java.io.IOException) { null } catch (_: SecurityException) { null }
    }

    suspend fun reviewAlignedSequence(
        bank: Rank15PublicCandidateBundle,
        rank15: IntArray,
    ): Rank15PublicCandidateBundle.Review = withContext(Dispatchers.Default) {
        bank.reviewAlignedSequence(rank15.copyOf())
    }

    /**
     * Opt-in policy-scored review: reads the signed engine policy of the active OTA bundle
     * and runs the round-4 policy engine only while the same verified bank/policy lease is held.
     * Returns null when the bank no longer matches, no policy is active, or the engine is unsupported;
     * callers can reload or keep [reviewAlignedSequence].
     * [mode] 0 = normal, 1 = whisper variant. [rateBucket] is the measured rate for local lookup
     * (default 1 is only the baseline reference). Still candidate-only and not wired to live capture.
     */
    suspend fun reviewWithActivePolicy(
        context: Context,
        bank: Rank15PublicCandidateBundle,
        rank15: IntArray,
        mode: Int = 0,
        rateBucket: String = "1",
    ): Rank15PublicCandidateBundle.PolicyReview? = withContext(Dispatchers.IO) {
        AndroidRecognizerData.open(context)?.use { store ->
            AndroidRecognizerData.withBoundPolicy(store, bank) { policy ->
                val sequence = rank15.copyOf()
                if (!policy.localJoinEnabled || !policy.modeSplit || mode !in 0..1)
                    return@withBoundPolicy bank.policyReviewAlignedSequence(sequence, policy, mode)
                Rank15LocalDb.open(context, policy, mode, rateBucket)?.use { local ->
                    bank.policyReviewWithLocal(sequence, policy, mode, local)
                } ?: if (policy.localPublicFallback) bank.policyReviewAlignedSequence(sequence, policy, mode) else null
            }
        }
    }
}
