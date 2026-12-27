package kr.kivilab.appbot

import java.io.File
import java.util.UUID

/**
 * The phone's system roots as one PEM file in the app's private files, so node and python trust what the phone
 * trusts. OpenSSL looks up roots in a folder by hash name, which the Android folder does not match, so node and
 * python read this single file instead. Only the system folders are read; user-added certificates are never copied.
 * The file is rewritten when a folder, the app build or the system changes. With no certificate found nothing is
 * written, null is returned and the caller starts with no certificate variables. Verification stays on.
 */
object SystemCaBundle {
    private const val NAME = "system-ca.pem"
    private const val BEGIN = "-----BEGIN CERTIFICATE-----"
    private const val END = "-----END CERTIFICATE-----"
    private const val MAX_CERT_BYTES = 16_384
    private const val MAX_CERTS = 512

    /**
     * The bundle path, rewritten first when the folders or [build] changed. Null when no folder holds a certificate;
     * then any older bundle is removed so no stale trust file is left behind.
     */
    fun ensure(filesDir: File, sources: List<File> = systemFolders(), build: String = ""): File? {
        val certs = File(filesDir, "certs").apply { mkdirs() }
        val target = File(certs, NAME)
        val marker = File(certs, "$NAME.stamp")
        val stamp = sources.joinToString(";") { signature(it) } + " build=" + build
        if (target.isFile && marker.isFile && marker.readText() == stamp) return target
        if (!write(target, sources)) {
            target.delete()
            marker.delete()
            return null
        }
        marker.writeText(stamp)
        return target
    }

    /** One folder: the bundle of that folder. */
    fun ensure(filesDir: File, source: File): File? = ensure(filesDir, listOf(source))

    /**
     * Writes the certificates of the FIRST folder that holds at least one of them to [target], through a temporary file
     * and a rename. Returns false, and writes nothing, when no folder holds one. Files that cannot be read are skipped.
     */
    fun write(target: File, sources: List<File> = systemFolders()): Boolean {
        val pem = sources.asSequence().map { pemOf(it) }.firstOrNull { it.isNotEmpty() } ?: return false
        val tmp = File(target.absoluteFile.parentFile, "certificates-${UUID.randomUUID()}.tmp")
        try {
            tmp.writeText(pem, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.delete()
                check(tmp.renameTo(target))
            }
            return true
        } finally {
            tmp.delete()
        }
    }

    /** One folder: the bundle of that folder. */
    fun write(target: File, source: File): Boolean = write(target, listOf(source))

    /** The environment variables that point node and python at [bundle]; none when there is no bundle. */
    fun environmentFor(bundle: File?): Map<String, String> =
        if (bundle == null) emptyMap()
        else mapOf("SSL_CERT_FILE" to bundle.path, "NODE_EXTRA_CA_CERTS" to bundle.path)

    /** The platform folder first, then the legacy system folder: the first one that holds a certificate is used. */
    fun systemFolders(): List<File> =
        listOf(File("/apex/com.android.conscrypt/cacerts"), File("/system/etc/security/cacerts"))

    /** The certificates of one folder, in name order; empty when it has none or more than [MAX_CERTS] files. */
    private fun pemOf(dir: File): String {
        val files = dir.listFiles().orEmpty()
        if (files.size > MAX_CERTS) return ""
        val pem = StringBuilder()
        files.filter { it.isFile && it.length() in 20..MAX_CERT_BYTES }.sortedBy { it.name }.forEach { file ->
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return@forEach
            pem.append(certificates(text))
        }
        return pem.toString()
    }

    /** Only the text from a BEGIN line to its END line, each block kept whole; anything around it is dropped. */
    private fun certificates(text: String): String {
        val out = StringBuilder()
        var block: StringBuilder? = null
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line == BEGIN) block = StringBuilder()
            val open = block ?: continue
            open.append(line).append('\n')
            if (line == END) {
                out.append(open)
                block = null
            }
        }
        return out.toString()
    }

    /**
     * File count, newest modification time, and a hash of every name and length: a changed, added or removed
     * certificate is noticed even where the system image gives every file the same time.
     */
    private fun signature(source: File): String {
        val files = source.listFiles().orEmpty().sortedBy { it.name }
        val names = files.joinToString("\n") { "${it.name} ${it.length()}" }.hashCode()
        return "${files.size} ${files.maxOfOrNull { it.lastModified() } ?: 0L} $names"
    }
}
