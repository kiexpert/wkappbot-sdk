package kr.kivilab.appbot.ui

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Explicit optional offline review load only; never called by live capture. */
internal object FinalsPublicExperimentalAssets {
    suspend fun load(context: Context): FinalsPublicExperimentalBundle? = withContext(Dispatchers.IO) {
        try {
            FinalsPublicExperimentalBundle.load(context.assets.open(FinalsPublicExperimentalBundle.ASSET_PATH))
        } catch (_: java.io.IOException) { null }
    }
}
