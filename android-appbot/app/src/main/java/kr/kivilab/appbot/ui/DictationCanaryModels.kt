package kr.kivilab.appbot.ui

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest

/** Pinned, data-only canary models; not a language-quality or product catalogue claim. */
internal object DictationCanaryModels {
    suspend fun prepareInstalled(context: Context): Boolean = DictationModelDownload.prepare(context)

    val asr = OfflineWhisperSession.Model(77_691_713, "be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21")
    val vad = OfflineWhisperSession.Model(885_098, "2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987")

    fun exists(context: Context, model: OfflineWhisperSession.Model): Boolean {
        val file = context.noBackupFilesDir.toPath().resolve("offline-models").resolve(model.sha256 + ".model")
        return try { Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) == model.size }
        catch (_: IOException) { false }
    }

    fun importOwnerSelection(context: Context, uri: Uri, model: OfflineWhisperSession.Model): Boolean {
        if (uri.scheme != "content" || uri.authority.isNullOrEmpty() || !uri.isHierarchical ||
            DocumentsContract.isTreeUri(uri)) return false
        val root = context.noBackupFilesDir.toPath().resolve("offline-models")
        return try {
            Files.createDirectories(root)
            if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return false
            val partial = Files.createTempFile(root, ".model-", ".part")
            try {
                val afd = context.contentResolver.openAssetFileDescriptor(uri, "r") ?: return false
                afd.use { fd ->
                    val stat = Os.fstat(fd.fileDescriptor)
                    val offset = fd.startOffset
                    val length = fd.declaredLength
                    if (!OsConstants.S_ISREG(stat.st_mode) || offset < 0 ||
                        stat.st_size < offset || stat.st_size - offset < model.size ||
                        (length != AssetFileDescriptor.UNKNOWN_LENGTH && length != model.size) ||
                        (length == AssetFileDescriptor.UNKNOWN_LENGTH && (offset != 0L || stat.st_size != model.size))
                    ) return false
                    fd.createInputStream().use { input ->
                        FileOutputStream(partial.toFile()).use { out ->
                            val hash = MessageDigest.getInstance("SHA-256")
                            val buffer = ByteArray(65536)
                            var remaining = model.size
                            while (remaining > 0L) {
                                val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                                if (n <= 0) return false
                                hash.update(buffer, 0, n)
                                out.write(buffer, 0, n)
                                remaining -= n
                            }
                            if (input.read() != -1 || hash.digest().joinToString("") {
                                    "%02x".format(it.toInt() and 0xff)
                                } != model.sha256) return false
                            out.fd.sync()
                        }
                    }
                }
                Files.move(partial, root.resolve(model.sha256 + ".model"), ATOMIC_MOVE)
                true
            } finally { Files.deleteIfExists(partial) }
        } catch (_: IOException) { false }
        catch (_: SecurityException) { false }
        catch (_: ErrnoException) { false }
    }
}
