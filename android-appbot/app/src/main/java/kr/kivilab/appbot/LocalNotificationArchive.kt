package kr.kivilab.appbot

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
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
            it.execSQL("CREATE TABLE IF NOT EXISTS notification_readers (pairing_id TEXT PRIMARY KEY)")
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

    fun sharedPairings(context: Context): Set<String> = synchronized(lock) {
        if (!File(root(context), "archive.sqlite").isFile) return@synchronized emptySet()
        db(context).use { db ->
            db.rawQuery("SELECT pairing_id FROM notification_readers", null).use { rows ->
                buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
            }
        }
    }

    private fun isShared(db: SQLiteDatabase, pairId: String): Boolean =
        db.rawQuery("SELECT 1 FROM notification_readers WHERE pairing_id=?", arrayOf(pairId))
            .use { it.moveToFirst() }

    fun share(context: Context, choices: Map<String, Boolean>) = synchronized(lock) {
        db(context).use { db ->
            db.beginTransaction()
            try {
                for ((pairId, allowed) in choices) {
                    if (allowed) check(db.insertWithOnConflict("notification_readers", null, ContentValues().apply {
                        put("pairing_id", pairId)
                    }, SQLiteDatabase.CONFLICT_REPLACE) >= 0)
                    else db.delete("notification_readers", "pairing_id=?", arrayOf(pairId))
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    fun readShared(context: Context, pairId: String, after: Long, limit: Int, fragmentOffset: Int, fragmentKey: String?,
                   deviceName: String, deviceHint: String): JSONObject = synchronized(lock) {
        val failure = JSONObject().put("ok", false).put("error", "device_notification_access_not_shared")
        if (!File(root(context), "archive.sqlite").isFile) return@synchronized failure
        db(context).use { db ->
            if (!isShared(db, pairId)) return@synchronized failure
            val items = JSONArray()
            var next = after
            var more = false
            var bytes = 0
            var fragment: JSONObject? = null
            var nextFragmentOffset = 0
            db.rawQuery("SELECT sequence,observed,LENGTH(payload) FROM event WHERE source=? AND sequence>? ORDER BY sequence LIMIT ?",
                arrayOf(NOTIFICATION, after.toString(), (limit + 1).toString())).use { rows ->
                val labels = mutableMapOf<String, String>()
                while (rows.moveToNext()) {
                    if (items.length() == limit) { more = true; break }
                    val seq = rows.getLong(0)
                    val raw = JSONObject(readPayload(db, seq, rows.getInt(2)))
                    val pkg = raw.optString("package")
                    val label = labels.getOrPut(pkg) {
                        runCatching {
                            @Suppress("DEPRECATION") val info = context.packageManager.getApplicationInfo(pkg, 0)
                            context.packageManager.getApplicationLabel(info).toString()
                        }.getOrDefault(pkg)
                    }
                    val entry = DeviceNotificationEntry.render(raw, seq, rows.getLong(1), deviceName, deviceHint, label)
                    val encoded = entry.toString()
                    val entrySize = encoded.toByteArray(Charsets.UTF_8).size
                    if (fragmentOffset != 0 || entrySize > 128_000) {
                        if (items.length() != 0) { more = true; break }
                        val end = DeviceNotificationEntry.fragmentEnd(encoded, fragmentOffset)
                            ?: return@synchronized JSONObject().put("ok", false).put("error", "invalid_fragment_offset")
                        val key = MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray(Charsets.UTF_8))
                            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                        if (fragmentKey != null && fragmentKey != key) return@synchronized JSONObject()
                            .put("ok", false).put("error", "fragment_changed").put("restartAfterSequence", after)
                        val last = end == encoded.length
                        fragment = JSONObject().put("sequence", seq).put("offset", fragmentOffset)
                            .put("encoding", "json").put("fragmentKey", key).put("text", encoded.substring(fragmentOffset, end))
                            .put("complete", last).put("trust", "data")
                        if (last) {
                            next = seq
                            more = rows.moveToNext()
                        } else {
                            nextFragmentOffset = end
                            more = true
                        }
                        break
                    }
                    if (items.length() > 0 && bytes + entrySize > 128_000) { more = true; break }
                    items.put(entry)
                    bytes += entrySize
                    next = seq
                }
            }
            if (fragmentOffset > 0 && fragment == null)
                return@synchronized JSONObject().put("ok", false).put("error", "invalid_fragment_offset")
            JSONObject().put("ok", true).put("source", NOTIFICATION).put("notifications", items)
                .put("notificationFragment", fragment ?: JSONObject.NULL).put("nextFragmentOffset", nextFragmentOffset)
                .put("nextAfterSequence", next).put("hasMore", more).put("fullHistoryGuaranteed", false)
        }
    }

    /** Android CursorWindow has a size ceiling; read text in Unicode character slices. */
    private fun readPayload(db: SQLiteDatabase, sequence: Long, count: Int): String = buildString {
        var offset = 1
        while (offset <= count) {
            db.rawQuery("SELECT SUBSTR(payload,?,32768) FROM event WHERE sequence=?",
                arrayOf(offset.toString(), sequence.toString())).use { value ->
                check(value.moveToFirst())
                append(value.getString(0))
            }
            offset += 32_768
        }
    }

    private fun statusAndFlush(context: Context, db: SQLiteDatabase): JSONObject {
        val git = LocalArchiveGit(File(root(context), "archive.git"))
        var position = 0L
        val gitReady = runCatching {
            position = git.position()
            db.rawQuery("SELECT sequence,source,observed,LENGTH(payload) FROM event WHERE sequence>? ORDER BY sequence",
                arrayOf(position.toString())).use { rows ->
                while (rows.moveToNext()) {
                    val seq = rows.getLong(0)
                    val observed = rows.getLong(2)
                    val envelope = JSONObject().put("source", rows.getString(1)).put("observedAtMs", observed)
                        .put("data", JSONObject(readPayload(db, seq, rows.getInt(3))))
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
