package kr.kivilab.appbot.ui

import android.content.Context
import android.database.sqlite.SQLiteException

/** Adapter wiring for the one canonical app-private text archive. No storage opens for previews. */
internal fun privateOfflineDictationResults(context: Context): OfflineDictationResults {
    val app = context.applicationContext
    return OfflineDictationResults(sink = { sessionId, sequence, spokenAt, text, imeEligible ->
        val write = try {
            PrivateDictationArchive.open(app).use { archive ->
                if (archive.appendFinal(sessionId, sequence, spokenAt, text, imeEligible)) {
                    OfflineDictationResults.Write.INSERTED
                } else {
                    OfflineDictationResults.Write.ALREADY_EXISTS
                }
            }
        } catch (_: SQLiteException) {
            OfflineDictationResults.Write.TEMPORARILY_UNAVAILABLE
        }
        DictationArchiveRefresh.current.afterWrite(write)
    })
}
