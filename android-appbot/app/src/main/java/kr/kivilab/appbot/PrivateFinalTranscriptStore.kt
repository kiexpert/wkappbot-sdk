package kr.kivilab.appbot

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.io.File

/**
 * Local finalized text only. Use from a worker, not the IME/UI main thread.
 * No export surface; owner-facing callers decide when to invoke deletion.
 */
internal class PrivateFinalTranscriptStore private constructor(file: File) :
    FinalTranscriptStore, Closeable {
    private val db = SQLiteDatabase.openOrCreateDatabase(file, null).also { handle ->
        try {
            handle.setForeignKeyConstraintsEnabled(true)
            handle.execSQL("PRAGMA secure_delete = ON")
            handle.beginTransaction()
            try {
                when (handle.version) {
                    0 -> {
                        handle.execSQL(
                            """CREATE TABLE transcript_session (
                                id INTEGER PRIMARY KEY AUTOINCREMENT,
                                started_at INTEGER NOT NULL
                            )""",
                        )
                        handle.execSQL(
                            """CREATE TABLE transcript_final (
                                id INTEGER PRIMARY KEY AUTOINCREMENT,
                                session_id INTEGER NOT NULL REFERENCES transcript_session(id) ON DELETE CASCADE,
                                sequence INTEGER NOT NULL,
                                finalized_at INTEGER NOT NULL,
                                body TEXT NOT NULL,
                                UNIQUE(session_id, sequence)
                            )""",
                        )
                        handle.version = 1
                    }
                    1 -> Unit
                    else -> error("Unsupported local transcript schema")
                }
                handle.setTransactionSuccessful()
            } finally {
                handle.endTransaction()
            }
        } catch (failure: Throwable) {
            handle.close()
            throw failure
        }
    }

    @Synchronized
    override fun beginSession(startedAtEpochMillis: Long): FinalTranscriptStore.Session {
        val id = db.insertOrThrow("transcript_session", null, ContentValues().apply {
            put("started_at", startedAtEpochMillis)
        })
        return FinalTranscriptStore.Session(id, startedAtEpochMillis)
    }

    @Synchronized
    override fun append(final: FinalTranscriptStore.Final): Boolean {
        require(final.sequence >= 0 && final.text.isNotBlank())
        db.beginTransaction()
        try {
            val sessionId = final.session.id.toString()
            // A deleted/unknown session must not be recreated by an outstanding callback.
            db.rawQuery("SELECT started_at FROM transcript_session WHERE id = ?", arrayOf(sessionId)).use {
                check(it.moveToFirst() && it.getLong(0) == final.session.startedAtEpochMillis) {
                    "Unknown local transcript session"
                }
            }
            val duplicate = db.rawQuery(
                "SELECT 1 FROM transcript_final WHERE session_id = ? AND sequence = ?",
                arrayOf(sessionId, final.sequence.toString()),
            ).use { it.moveToFirst() }
            if (!duplicate) {
                db.insertOrThrow("transcript_final", null, ContentValues().apply {
                    put("session_id", final.session.id)
                    put("sequence", final.sequence)
                    put("finalized_at", final.finalizedAtEpochMillis)
                    put("body", final.text)
                })
            }
            db.setTransactionSuccessful()
            return !duplicate
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    override fun recentFinals(limit: Int): List<FinalTranscriptStore.Final> {
        require(limit >= 0)
        if (limit == 0) return emptyList()
        return db.rawQuery(
            """SELECT s.id, s.started_at, f.sequence, f.finalized_at, f.body
               FROM transcript_final f JOIN transcript_session s ON s.id = f.session_id
               ORDER BY f.id DESC LIMIT ?""",
            arrayOf(limit.toString()),
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    add(
                        FinalTranscriptStore.Final(
                            FinalTranscriptStore.Session(rows.getLong(0), rows.getLong(1)),
                            rows.getLong(2),
                            rows.getLong(3),
                            rows.getString(4),
                        ),
                    )
                }
            }
        }
    }

    @Synchronized
    override fun deleteSession(sessionId: Long) {
        db.delete("transcript_session", "id = ?", arrayOf(sessionId.toString()))
    }

    @Synchronized
    override fun deleteAll() {
        // Cascades to final rows; do not reset SQLite's session ID counter.
        db.delete("transcript_session", null, null)
    }

    @Synchronized
    override fun close() = db.close()

    companion object {
        private const val NAME = "finalized-transcripts.sqlite"

        fun open(context: Context): PrivateFinalTranscriptStore =
            PrivateFinalTranscriptStore(File(context.noBackupFilesDir, NAME))
    }
}
