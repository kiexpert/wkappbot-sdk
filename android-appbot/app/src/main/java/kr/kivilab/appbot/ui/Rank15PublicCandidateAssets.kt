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
     * ([DictationEngineOta.activePolicy]) and runs the round-4 policy engine. Returns null when no
     * policy is active or this engine does not support it, so callers can keep [reviewAlignedSequence].
     * [mode] 0 = normal, 1 = whisper variant. Still candidate-only and not wired to live capture.
     */
    suspend fun reviewWithActivePolicy(
        context: Context,
        bank: Rank15PublicCandidateBundle,
        rank15: IntArray,
        mode: Int = 0,
    ): Rank15PublicCandidateBundle.PolicyReview? = withContext(Dispatchers.Default) {
        val policy = DictationEngineOta.activePolicy(context) ?: return@withContext null
        bank.policyReviewAlignedSequence(rank15.copyOf(), policy, mode)
    }
}
