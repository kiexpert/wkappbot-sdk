package kr.kivilab.appbot.ui

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Optional offline review bank. Deliberately not connected to the live capture path. */
internal object Rank15PublicCandidateAssets {
    suspend fun load(context: Context): Rank15PublicCandidateBundle? = withContext(Dispatchers.IO) {
        try {
            Rank15PublicCandidateBundle.load(context.assets.open(Rank15PublicCandidateBundle.ASSET_PATH))
        } catch (_: java.io.IOException) { null }
    }

    suspend fun reviewAlignedSequence(
        bank: Rank15PublicCandidateBundle,
        rank15: IntArray,
    ): Rank15PublicCandidateBundle.Review = withContext(Dispatchers.Default) {
        bank.reviewAlignedSequence(rank15.copyOf())
    }
}
