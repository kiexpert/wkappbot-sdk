package kr.kivilab.appbot.ui

import android.database.sqlite.SQLiteDatabase
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

/** Explicit authorized local-only creation, no overwrite. Build a complete empty v2 DB
 * beside the destination, close and fsync it, then atomically link without replacement.
 * Existing files (even malformed/dangling) are never overwritten or deleted. */
internal object Rank15LocalCandidateBootstrap {
    enum class Outcome { CREATED, EXISTS, REVOKED, UNAVAILABLE }

    private fun present(file: File): Boolean = try {
        Os.lstat(file.path)
        true
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.ENOENT) false else throw e
    }

    fun ensure(file: File, authorized: () -> Boolean): Outcome {
        if (file.name != Rank15LocalCandidateSchema.DB_NAME || file.parentFile == null) return Outcome.UNAVAILABLE
        val parent = file.parentFile ?: return Outcome.UNAVAILABLE
        var temp: File? = null
        try {
            if (parent.canonicalFile != parent || !parent.isDirectory) return Outcome.UNAVAILABLE
            if (!authorized()) return Outcome.REVOKED
            // lstat sees a dangling link too; never follow or replace it.
            if (present(file)) return Outcome.EXISTS
            if (file.canonicalFile != file) return Outcome.UNAVAILABLE
            val candidate = File.createTempFile(".rank15-v2-", ".db", parent)
            temp = candidate
            Os.chmod(candidate.path, 384) // 0600, inside app-private no-backup directory.
            if (candidate.canonicalFile != candidate || !authorized()) return Outcome.REVOKED
            SQLiteDatabase.openDatabase(candidate.path, null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
                val deleteJournal = db.rawQuery("PRAGMA journal_mode=DELETE", null).use { c ->
                    c.moveToFirst() && c.getString(0).equals("delete", ignoreCase = true)
                }
                if (!deleteJournal || !Rank15LocalCandidateSchema.initializeFresh(db, authorized) ||
                    !Rank15LocalCandidateSchema.ready(db)) return Outcome.UNAVAILABLE
            }
            // No WAL/journal dependency may survive publication.
            if (listOf("-wal", "-shm", "-journal").any { present(File(candidate.path + it)) })
                return Outcome.UNAVAILABLE
            FileOutputStream(candidate, true).use { it.fd.sync() }
            if (!authorized()) return Outcome.REVOKED
            // Commit admission point. No operation follows an existing path or replaces it.
            try { Os.link(candidate.path, file.path) }
            catch (e: ErrnoException) {
                if (e.errno == OsConstants.EEXIST) return Outcome.EXISTS
                throw e
            }
            // Android public SDK does not expose O_DIRECTORY or O_NOFOLLOW.
            // NIO's NOFOLLOW_LINKS opens the actual private directory without following a final symlink.
            val before = Os.lstat(parent.path)
            if (!OsConstants.S_ISDIR(before.st_mode)) return Outcome.UNAVAILABLE
            FileChannel.open(parent.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { dir ->
                val current = Os.lstat(parent.path)
                if (!OsConstants.S_ISDIR(current.st_mode) || current.st_dev != before.st_dev ||
                    current.st_ino != before.st_ino) return Outcome.UNAVAILABLE
                dir.force(true)
            }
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
