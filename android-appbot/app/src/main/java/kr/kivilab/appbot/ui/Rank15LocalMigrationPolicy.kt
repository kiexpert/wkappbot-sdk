package kr.kivilab.appbot.ui

import android.content.Context
import kr.kivilab.appbot.ui.recognizerdata.Kind
import kr.kivilab.appbot.ui.recognizerdata.RecognizerDataTrustRoot
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest

/** Never invalidate an existing v1 signed local join merely because capture is authorized.
 * Run only on the local database I/O worker. The APK asset listing is immutable for this process;
 * a keyed policy lease remains held through the complete migration transaction. */
internal object Rank15LocalMigrationPolicy {
    internal fun gate(
        rootAssets: Array<String>?,
        authorized: () -> Boolean,
        withVerifiedPolicy: (((Boolean) -> Boolean) -> Boolean),
        migrate: (() -> Boolean) -> Boolean,
    ): Boolean {
        if (rootAssets == null || !authorized()) return false
        if (RecognizerDataTrustRoot.APK_ASSET !in rootAssets) return migrate(authorized)
        // A null/failed/busy/default policy is not proof of compatibility.
        return withVerifiedPolicy { compatible ->
            compatible && authorized() && migrate { compatible && authorized() }
        }
    }

    fun withPermission(context: Context, authorized: () -> Boolean,
        migrate: (() -> Boolean) -> Boolean): Boolean = try {
        gate(context.assets.list(""), authorized, { work -> withPolicyLease(context, work) }, migrate)
    } catch (failure: IOException) {
        if (failure is InterruptedIOException || failure is java.nio.channels.FileLockInterruptionException ||
            failure is java.nio.channels.ClosedByInterruptException) throw failure
        false
    } catch (_: SecurityException) { false }
    catch (failure: RuntimeException) {
        if (failure is java.util.concurrent.CancellationException) throw failure
        false
    }

    private fun withPolicyLease(context: Context, work: (Boolean) -> Boolean): Boolean {
        // Do not create an OTA store just to decide local migration. Existing exact marker,
        // state and lock files must be present before opening the normal verified store.
        val root = context.noBackupFilesDir.toPath().toRealPath().resolve("recognizer-data-v1")
        if (!Files.isDirectory(root, NOFOLLOW_LINKS) || root.toRealPath() != root ||
            !listOf(".initialized-v3","active.bin",".store-lock").all {
                Files.isRegularFile(root.resolve(it), NOFOLLOW_LINKS)
            }) return false
        val store = AndroidRecognizerData.open(context) ?: return false
        store.use {
            store.acquire().use { lease ->
                if (lease.version <= 0) return false
                val entry = lease.descriptor(Kind.RANK15_POLICY) ?: return false
                val file = lease.file(Kind.RANK15_POLICY) ?: return false
                if (entry.size !in 1L..Rank15EnginePolicy.FILE_CAP.toLong()) return false
                val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
                    // Entry size is bounded by the closed policy cap above. Require exact
                    // length and EOF; the shared manifest reader is intentionally capped at 8KiB.
                    ByteArray(entry.size.toInt()).also { data ->
                        var at = 0
                        while (at < data.size) {
                            val n = input.read(data, at, data.size - at)
                            if (n <= 0) return false
                            at += n
                        }
                        if (input.read() != -1) return false
                    }
                }
                val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                if (bytes.size.toLong() != entry.size || hash != entry.sha256) return false
                val policy = Rank15EnginePolicy.parse(bytes) ?: return false
                // RecognizerDataStore holds a process/file lock and a live verified lease.
                // activate()/rollback() require leases==0, so this cannot change mid-commit.
                return work(policy.compatibleWithLocalDb(2))
            }
        }
    }
}
