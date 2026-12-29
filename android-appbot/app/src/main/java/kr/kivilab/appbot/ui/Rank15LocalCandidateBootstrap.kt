package kr.kivilab.appbot.ui

import android.database.sqlite.SQLiteDatabase
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Explicit authorized local-only creation, no overwrite. Build a complete empty v2 DB
 * beside the destination, close and fsync it, then atomically rename without replacement.
 * Existing files (even malformed/dangling) are never overwritten or deleted. */
internal object Rank15LocalCandidateBootstrap {
    enum class Outcome { CREATED, EXISTS, REVOKED, UNAVAILABLE }

    // Fixed categories only; test observer never receives file paths, PCM, or exception text.
    enum class Stage {
        VALIDATE_PARENT, CHECK_DESTINATION, CREATE_TEMP, OPEN_SQLITE, DELETE_JOURNAL,
        FRESH_PRECHECK, FRESH_DDL, FRESH_VERIFY, POSTCOMMIT_VERIFY, CLOSE_SQLITE,
        CHECK_SIDECARS, SYNC_TEMP, OPEN_PARENT, VALIDATE_DESCRIPTOR, RENAME_DESTINATION,
        RENAME_EXISTS, RENAME_JNI_UNAVAILABLE, RENAME_UNSUPPORTED, RENAME_DENIED, RENAME_INVALID, RENAME_IO, SYNC_PARENT, DONE,
    }

    private object Native {
        @JvmStatic external fun renameNoReplace(parent: String, temporary: String, dev: Long, ino: Long,
                                               tempDev: Long, tempIno: Long): Int
    }

    private fun present(file: File): Boolean = try {
        Os.lstat(file.path)
        true
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.ENOENT) false else throw e
    }

    fun ensure(file: File, authorized: () -> Boolean): Outcome = ensure(file, {}, authorized)

    fun ensure(file: File, observe: (Stage) -> Unit, authorized: () -> Boolean): Outcome {
        if (file.name != Rank15LocalCandidateSchema.DB_NAME || file.parentFile == null) return Outcome.UNAVAILABLE
        val parent = file.parentFile ?: return Outcome.UNAVAILABLE
        var temp: File? = null
        try {
            observe(Stage.VALIDATE_PARENT)
            if (parent.canonicalFile != parent || !parent.isDirectory) return Outcome.UNAVAILABLE
            if (!authorized()) return Outcome.REVOKED
            // lstat sees a dangling link too; never follow or replace it.
            observe(Stage.CHECK_DESTINATION)
            if (present(file)) return Outcome.EXISTS
            if (file.canonicalFile != file) return Outcome.UNAVAILABLE
            observe(Stage.CREATE_TEMP)
            val candidate = File.createTempFile(".rank15-v2-", ".db", parent)
            temp = candidate
            Os.chmod(candidate.path, 384) // 0600, inside app-private no-backup directory.
            if (candidate.canonicalFile != candidate || !authorized()) return Outcome.REVOKED
            observe(Stage.OPEN_SQLITE)
            SQLiteDatabase.openDatabase(candidate.path, null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
                observe(Stage.DELETE_JOURNAL)
                val deleteJournal = db.rawQuery("PRAGMA journal_mode=DELETE", null).use { c ->
                    c.moveToFirst() && c.getString(0).equals("delete", ignoreCase = true)
                }
                if (!deleteJournal || !Rank15LocalCandidateSchema.initializeFresh(db, authorized) { stage ->
                    observe(stage)
                }) return Outcome.UNAVAILABLE
                observe(Stage.POSTCOMMIT_VERIFY)
                if (!Rank15LocalCandidateSchema.ready(db)) return Outcome.UNAVAILABLE
                observe(Stage.CLOSE_SQLITE)
            }
            // No WAL/journal dependency may survive publication.
            observe(Stage.CHECK_SIDECARS)
            if (listOf("-wal", "-shm", "-journal").any { present(File(candidate.path + it)) })
                return Outcome.UNAVAILABLE
            observe(Stage.SYNC_TEMP)
            FileOutputStream(candidate, true).use { it.fd.sync() }
            if (!authorized()) return Outcome.REVOKED
            // Public SDK lacks O_DIRECTORY/O_NOFOLLOW. The private, canonical parent
            // must already exist as an actual directory. Bind fsync to its verified inode,
            // before admitting native atomic no-replacement rename. Never use the descriptor on mismatch.
            observe(Stage.OPEN_PARENT)
            if (parent.canonicalFile != parent) return Outcome.UNAVAILABLE
            val before = Os.lstat(parent.path)
            if (!OsConstants.S_ISDIR(before.st_mode)) return Outcome.UNAVAILABLE
            val dir = Os.open(parent.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK, 0)
            try {
                observe(Stage.VALIDATE_DESCRIPTOR)
                val bound = Os.fstat(dir)
                val current = Os.lstat(parent.path)
                if (!OsConstants.S_ISDIR(bound.st_mode) || !OsConstants.S_ISDIR(current.st_mode) ||
                    bound.st_dev != before.st_dev || bound.st_ino != before.st_ino ||
                    current.st_dev != bound.st_dev || current.st_ino != bound.st_ino ||
                    parent.canonicalFile != parent) return Outcome.UNAVAILABLE
                val source = Os.lstat(candidate.path)
                if (!OsConstants.S_ISREG(source.st_mode)) return Outcome.UNAVAILABLE
                observe(Stage.RENAME_DESTINATION)
                if (!authorized()) return Outcome.REVOKED
                val result = try {
                    System.loadLibrary("wk_shorthand_jni")
                    Native.renameNoReplace(parent.path, candidate.name, bound.st_dev, bound.st_ino,
                        source.st_dev, source.st_ino)
                } catch (_: LinkageError) {
                    observe(Stage.RENAME_JNI_UNAVAILABLE)
                    return Outcome.UNAVAILABLE
                }
                when (result) {
                    0 -> Unit
                    1 -> { observe(Stage.RENAME_EXISTS); return Outcome.EXISTS }
                    2 -> { observe(Stage.RENAME_UNSUPPORTED); return Outcome.UNAVAILABLE }
                    3 -> { observe(Stage.RENAME_DENIED); return Outcome.UNAVAILABLE }
                    4 -> { observe(Stage.RENAME_INVALID); return Outcome.UNAVAILABLE }
                    else -> { observe(Stage.RENAME_IO); return Outcome.UNAVAILABLE }
                }
                observe(Stage.SYNC_PARENT)
                Os.fsync(dir)
            } finally { Os.close(dir) }
            observe(Stage.DONE)
            return Outcome.CREATED
        } catch (_: IOException) { return Outcome.UNAVAILABLE }
        catch (_: ErrnoException) { return Outcome.UNAVAILABLE }
        catch (_: SecurityException) { return Outcome.UNAVAILABLE }
        catch (_: UnsupportedOperationException) { return Outcome.UNAVAILABLE }
        finally {
            // Only this operation's own randomly named unpublished file and sidecars.
            temp?.let { candidate ->
                candidate.delete()
                listOf("-wal", "-shm", "-journal").forEach { File(candidate.path + it).delete() }
            }
        }
    }
}
