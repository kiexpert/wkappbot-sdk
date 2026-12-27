package kr.kivilab.appbot.ui

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Explicit optional review only; no live capture, startup, or automatic use. */
internal object Rank15ObservationAssets {
    suspend fun load(context: Context): Rank15ObservationArchive? = withContext(Dispatchers.IO) {
        try {
            val original = Rank15PublicCandidateBundle.load(
                context.assets.open(Rank15PublicCandidateBundle.ASSET_PATH)
            ) ?: return@withContext null
            Rank15ObservationArchive.load(context.assets.open(Rank15ObservationArchive.ASSET_PATH), original)
        } catch (_: java.io.IOException) { null }
    }
}
