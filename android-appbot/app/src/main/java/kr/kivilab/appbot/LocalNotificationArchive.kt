package kr.kivilab.appbot

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** SQLite is the durable outbox. A failed Git write never drops the original event. */
internal object LocalNotificationArchive {
    private val lock = Any()
    const val NOTIFICATION = "android_notification"
    const val ACCESSIBILITY = "accessibility_viewport"

    private fun root(context: Context) = File(context.noBackupFilesDir, "notification-local-archive")
    private fun db(context: Context): SQLiteDatabase {
        val directory = root(context)
        check(directory.isDirectory || directory.mkdirs())
        return SQLiteDatabase.openOrCreateDatabase(File(directory, "archive.sqlite"), null).also {
            it.execSQL("CREATE TABLE IF NOT EXISTS event (sequence INTEGER PRIMARY KEY, identity TEXT NOT NULL UNIQUE, source TEXT NOT NULL, observed INTEGER NOT NULL, payload TEXT NOT NULL)")
        }
    }

    fun append(context: Context, source: String, record: JSONObject): JSONObject = synchronized(lock) {
        val payload = record.toString()
        val identity = MessageDigest.getInstance("SHA-256").digest("$source\n$payload".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        db(context).use { db ->
            val id = db.insertWithOnConflict("event", null, ContentValues().apply {
                put("source", source); put("identity", identity); put("payload", payload)
                put("observed", System.currentTimeMillis())
            }, SQLiteDatabase.CONFLICT_IGNORE)
            val result = statusAndFlush(context, db)
            result.put("recorded", id >= 0).put("duplicateSnapshot", id < 0)
        }
    }

    fun status(context: Context): JSONObject = synchronized(lock) {
        db(context).use { statusAndFlush(context, it) }
    }

    private fun statusAndFlush(context: Context, db: SQLiteDatabase): JSONObject {
        val git = LocalArchiveGit(File(root(context), "archive.git"))
        var position = 0L
        val gitReady = runCatching {
            position = git.position()
            db.rawQuery("SELECT sequence,source,observed,payload FROM event WHERE sequence>? ORDER BY sequence",
                arrayOf(position.toString())).use { rows ->
                while (rows.moveToNext()) {
                    val seq = rows.getLong(0)
                    val observed = rows.getLong(2)
                    val envelope = JSONObject().put("source", rows.getString(1)).put("observedAtMs", observed)
                        .put("data", JSONObject(rows.getString(3)))
                    git.append(seq, envelope.toString(), observed)
                    position = seq
                }
            }
        }.isSuccess
        val stats = JSONObject().put("ok", true).put("localOnly", true)
            .put("gitUpdated", gitReady).put("gitSequence", position)
            .put("fullHistoryGuaranteed", false)
        db.rawQuery("SELECT source, COUNT(*) FROM event GROUP BY source", null).use { rows ->
            while (rows.moveToNext()) stats.put(rows.getString(0), rows.getLong(1))
        }
        return stats
    }
}
