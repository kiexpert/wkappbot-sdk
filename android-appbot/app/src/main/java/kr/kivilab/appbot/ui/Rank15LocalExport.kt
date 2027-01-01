package kr.kivilab.appbot.ui

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import kr.kivilab.appbot.OwnerDbUpload
import java.io.File
import java.io.OutputStream
import java.nio.file.Files

/**
 * The owner's own copy of the whisper token database. Only the two buttons of [Rank15ExportControls] start it: no tool,
 * intent, broadcast or shell command does. The source is opened read-only and never changed; the private copy is
 * deleted in every case. Nothing about the contents is logged. Call on an I/O thread.
 */
internal class Rank15LocalExport(
    private val root: File,
    private val count: (File) -> Long?,
    /** Writes a consistent copy of the first file to the second, which does not exist yet, and answers its row count. */
    private val snapshot: (File, File) -> Long?,
) {
    enum class Problem { NO_DATABASE, COPY_FAILED, WRITE_FAILED }
    sealed interface Result {
        data object Cancelled : Result
        data class Saved(val rows: Long) : Result
        data class Sent(val rows: Long, val end: OwnerDbUpload.End) : Result
        data class Failed(val problem: Problem) : Result
    }

    private fun source(): File? = File(root, Rank15LocalCandidateSchema.DB_NAME)
        .takeIf { it.isFile && it.canonicalFile == it.absoluteFile }

    /** The rows now, or null when there is no database to read. */
    fun rows(): Long? = try { source()?.let(count) } catch (_: Exception) { null }

    fun exists(): Boolean = try { source() != null } catch (_: Exception) { false }

    /** [place] is null when the owner closed the picker: then nothing is read or written. */
    fun <P> save(place: P?, open: (P) -> OutputStream?): Result {
        if (place == null) return Result.Cancelled
        return withCopy { file, rows ->
            try {
                val out = open(place) ?: return@withCopy Result.Failed(Problem.WRITE_FAILED)
                val written = out.use { sink -> file.inputStream().use { it.copyTo(sink) } }
                if (written == file.length()) Result.Saved(rows) else Result.Failed(Problem.WRITE_FAILED)
            } catch (_: Exception) { Result.Failed(Problem.WRITE_FAILED) }
        }
    }

    /** [repo] is null when the owner closed the dialog: then nothing is read or sent. */
    fun send(repo: String?, upload: (String, File) -> OwnerDbUpload.End): Result {
        if (repo == null) return Result.Cancelled
        return withCopy { file, rows ->
            Result.Sent(rows, try { upload(repo, file) } catch (_: Exception) { OwnerDbUpload.End.FAILED })
        }
    }

    private fun withCopy(use: (File, Long) -> Result): Result = synchronized(lock) {
        var stage: File? = null
        try {
            val from = source() ?: return Result.Failed(Problem.NO_DATABASE)
            // A copy left by a killed process goes first.
            root.listFiles { file -> file.name.startsWith(STAGE) }?.forEach { it.deleteRecursively() }
            val dir = Files.createTempDirectory(root.toPath(), STAGE).toFile()
            stage = dir
            val copy = File(dir, Rank15LocalCandidateSchema.DB_NAME)
            val rows = snapshot(from, copy)
            if (rows == null || copy.length() == 0L) Result.Failed(Problem.COPY_FAILED) else use(copy, rows)
        } catch (_: Exception) {
            Result.Failed(Problem.COPY_FAILED)
        } finally { stage?.deleteRecursively() }
    }

    companion object {
        internal const val STAGE = ".rank15-export-"
        private const val READ = SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        private val lock = Any()
        // Android's default handler deletes a damaged database file; the owner's file stays as it is.
        private val keep = DatabaseErrorHandler { }

        fun of(context: Context) = Rank15LocalExport(context.applicationContext.noBackupFilesDir.canonicalFile,
            ::sqliteCount, ::sqliteSnapshot)

        private fun open(file: File) = SQLiteDatabase.openDatabase(file.path, null, READ, keep)
        private fun countRows(db: SQLiteDatabase): Long? =
            db.rawQuery("SELECT count(*) FROM local_rank15_observation", null).use { if (it.moveToFirst()) it.getLong(0) else null }

        internal fun sqliteCount(file: File): Long? = open(file).use { countRows(it) }

        /** VACUUM INTO reads one committed state, also while the writer is at work. SQLite before 3.27 refuses it. */
        internal fun sqliteSnapshot(source: File, target: File): Long? {
            open(source).use { it.execSQL("VACUUM INTO ?", arrayOf<Any>(target.path)) }
            return open(target).use { db ->
                val sound = db.rawQuery("PRAGMA quick_check", null).use { it.moveToFirst() && it.getString(0) == "ok" }
                if (sound) countRows(db) else null
            }
        }
    }
}
