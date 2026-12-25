package kr.kivilab.appbot.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/** Process-local, content-free notification of a successful archive append.
 * Keeps no row key, time, text, audio, or session data. Changes are conflated;
 * the existing UI still reads the authoritative private database on its I/O worker. */
internal class DictationArchiveRefresh {
    private val revision = MutableStateFlow(0L)
    fun currentRevision(): Long = revision.value

    /** Called only after the archive operation (and archive close) returns.
     * Duplicate/failed writes do not wake readers or change their outcome. */
    fun afterWrite(result: OfflineDictationResults.Write): OfflineDictationResults.Write {
        if (result == OfflineDictationResults.Write.INSERTED) revision.update { it + 1 }
        return result
    }

    /** Read observedRevision BEFORE querying the database. A write during the
     * query is therefore visible even if nobody was suspended in first() yet.
     * Cancellation propagates; the timeout preserves the existing poll fallback. */
    suspend fun awaitChange(observedRevision: Long, timeoutMs: Long = 1000): Boolean =
        withTimeoutOrNull(timeoutMs) {
            revision.first { it != observedRevision }
            true
        } ?: false

    companion object { val current = DictationArchiveRefresh() }
}
