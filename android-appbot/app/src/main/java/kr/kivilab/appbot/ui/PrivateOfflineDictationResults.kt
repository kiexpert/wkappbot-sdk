package kr.kivilab.appbot.ui

import android.content.Context
import android.database.sqlite.SQLiteException

/** Adapter wiring for the one canonical app-private text archive. No storage opens for previews. */
internal fun privateOfflineDictationResults(context: Context): OfflineDictationResults {
    val app = context.applicationContext
    return OfflineDictationResults(sink = object : OfflineDictationResults.Sink {
        override fun appendFinal(sessionId: String, sequence: Long, spokenAt: Long, text: String, imeEligible: Boolean): OfflineDictationResults.Write {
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
            return write
        }

        /** A filler-only word joins the last line only when that line is from the same capture session, is itself a filler
         * line (never a normal sentence), and is close and short enough ([DictationFillerFilter.mergedLine]); otherwise it
         * starts its own filler line. */
        override fun appendFiller(sessionId: String, sequence: Long, spokenAt: Long, filler: String, imeEligible: Boolean): OfflineDictationResults.FillerWrite {
            val result = try {
                PrivateDictationArchive.open(app).use { archive ->
                    val merged = archive.recent(1).firstOrNull()?.let { previous ->
                        val line = DictationFillerFilter.mergedLine(previous.original(), filler, spokenAt - previous.spokenAt(),
                            sameSession = previous.session() == sessionId)
                        if (line == null || previous.revision() != 0L || previous.correction() != null) null
                        else if (archive.rewriteOriginal(previous.session(), previous.sequence(), previous.original(), line)) line else null
                    }
                    if (merged != null) {
                        OfflineDictationResults.FillerWrite(OfflineDictationResults.Write.INSERTED, merged = true)
                    } else if (archive.appendFinal(sessionId, sequence, spokenAt, filler, imeEligible)) {
                        OfflineDictationResults.FillerWrite(OfflineDictationResults.Write.INSERTED)
                    } else {
                        OfflineDictationResults.FillerWrite(OfflineDictationResults.Write.ALREADY_EXISTS)
                    }
                }
            } catch (_: SQLiteException) {
                OfflineDictationResults.FillerWrite(OfflineDictationResults.Write.TEMPORARILY_UNAVAILABLE)
            }
            DictationArchiveRefresh.current.afterWrite(result.write)
            return result
        }
    })
}
