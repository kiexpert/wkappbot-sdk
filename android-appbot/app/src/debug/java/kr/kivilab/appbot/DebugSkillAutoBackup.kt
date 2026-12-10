package kr.kivilab.appbot

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract

/** Debug lab, foreground commits only. No service, scheduling, restore, or remote entry point. */
internal class DebugSkillAutoBackup(context: Context) {
    private val ctx = context.applicationContext
    private val resolver get() = ctx.contentResolver
    private val prefs get() = ctx.getSharedPreferences("debug-skill-auto-backup", Context.MODE_PRIVATE)

    enum class State { OFF, ON, NO_GRANT }
    enum class Result { NO_WRITE, VERIFIED, NO_GRANT, FAILED }

    fun state(): State = synchronized(lock) {
        val uri = chosenUri() ?: return@synchronized State.OFF
        if (hasReadWrite(uri)) State.ON else State.NO_GRANT
    }

    fun enable(uri: Uri, resultFlags: Int) = synchronized(lock) {
        require(uri.scheme == "content" && DocumentsContract.isTreeUri(uri))
        require(resultFlags and MODES == MODES) { "Choose a folder that allows reading and writing" }
        val previous = chosenUri()
        check(previous == null || previous == uri) { "Turn off the previous folder before choosing a new one" }
        val existingModes = persistedModes(uri)
        // Do not release an existing grant used by another AppBot feature.
        val ownedModes = (if (previous == uri) prefs.getInt(OWNED, 0) else 0) or (MODES and existingModes.inv())
        try {
            resolver.takePersistableUriPermission(uri, MODES)
            check(hasReadWrite(uri)) { "Folder access could not be saved" }
            check(prefs.edit().putString(TREE, uri.toString()).putInt(OWNED, ownedModes).commit()) {
                "Could not save the backup preference"
            }
        } catch (error: Exception) {
            release(uri, MODES and existingModes.inv())
            throw error
        }
    }

    fun disable() = synchronized(lock) {
        val previous = chosenUri()
        val ownedModes = prefs.getInt(OWNED, 0)
        // Switch the app off durably before doing anything with the provider grant.
        check(prefs.edit().remove(TREE).remove(OWNED).commit()) { "Could not save the backup preference" }
        if (previous != null) release(previous, ownedModes)
    }

    fun afterCommit(store: SkillRecoveryStore, id: String, previousHead: String?, newHead: String): Result =
        synchronized(lock) {
            if (previousHead == newHead) return@synchronized Result.NO_WRITE
            val uri = chosenUri() ?: return@synchronized Result.NO_WRITE
            if (!hasReadWrite(uri)) return@synchronized Result.NO_GRANT
            try {
                store.exportNew(id, uri, expectedHead = newHead) {
                    check(chosenUri() == uri && hasReadWrite(uri)) { "Folder access was removed" }
                }
                Result.VERIFIED
            } catch (_: Exception) {
                if (hasReadWrite(uri)) Result.FAILED else Result.NO_GRANT
            }
        }

    private fun chosenUri(): Uri? = prefs.getString(TREE, null)?.let(Uri::parse)
    private fun hasReadWrite(uri: Uri): Boolean = persistedModes(uri) and MODES == MODES
    private fun persistedModes(uri: Uri): Int {
        val permission = resolver.persistedUriPermissions.firstOrNull { it.uri == uri } ?: return 0
        return (if (permission.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
            (if (permission.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
    }

    private fun release(uri: Uri, modes: Int) {
        val active = modes and persistedModes(uri)
        if (active != 0) runCatching { resolver.releasePersistableUriPermission(uri, active) }
    }

    private companion object {
        private val lock = Any()
        private const val TREE = "folder"
        private const val OWNED = "labGrantModes"
        private const val MODES = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}
