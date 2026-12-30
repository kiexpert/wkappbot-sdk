package kr.kivilab.appbot.ui

import android.content.Context

/** Bridges the actual capture-owned candidate worker to private SQLite.
 * Only validated Rank15 codes cross this boundary; no raw PCM, labels or calls
 * to the lexical/LLM path. All schema and disk work stays on writer thread. */
internal class Rank15LocalCaptureOutput private constructor(
    private val writer: Rank15LocalCandidateWriter,
) : WkHushRank15Capture.Output, AutoCloseable {
    override fun beginRoute(routeGeneration: Long, authorized: () -> Boolean) {
        writer.beginRoute(routeGeneration, authorized)
    }
    override fun endRoute(routeGeneration: Long) {
        writer.endRoute(routeGeneration)
    }
    override fun offer(routeGeneration: Long, spanOrdinal: Long, codes: IntArray,
        spanSamples: Int, gainDb: Double) {
        writer.offer(routeGeneration, spanOrdinal, codes, spanSamples, gainDb)
    }
    override fun close() = writer.close()
    companion object {
        /** Owner only calls after explicit enable/visible request/current FGS and
         * the genuine owner route exists; callback is rechecked throughout I/O. */
        fun open(context: Context, authorized: () -> Boolean): Rank15LocalCaptureOutput? =
            if (!authorized()) null else try {
                Rank15LocalCaptureOutput(Rank15LocalCandidateWriter(context,
                    migrationAuthorized = authorized, captureAuthorized = authorized,
                    bootstrapAuthorized = authorized))
            } catch (_: RuntimeException) { null }
    }
}
