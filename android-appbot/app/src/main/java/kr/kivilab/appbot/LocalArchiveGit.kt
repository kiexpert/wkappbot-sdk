package kr.kivilab.appbot

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/** A private, bare Git journal with a single writer and no worktree, remotes, hooks or subprocesses. */
internal class LocalArchiveGit(private val dir: File) {
    private val head = File(dir, "refs/heads/archive")
    private val digestPattern = Regex("[a-f0-9]{40}")

    fun position(): Long {
        if (!head.exists()) return 0
        val ref = head.readText().trim()
        check(digestPattern.matches(ref))
        val obj = File(dir, "objects/${ref.take(2)}/${ref.drop(2)}")
        val commit = InflaterInputStream(obj.inputStream()).bufferedReader().use { it.readText() }
        return commit.substringAfter("\n\narchive event ").trim().toLong()
    }

    fun append(sequence: Long, body: String, whenMs: Long) {
        val position = position()
        check(sequence > position)
        if (!File(dir, "HEAD").isFile) {
            atomic(File(dir, "config"), "[core]\n\trepositoryformatversion = 0\n\tbare = true\n".toByteArray())
            atomic(File(dir, "HEAD"), "ref: refs/heads/archive\n".toByteArray())
        }
        val blob = objectHash("blob", (body + "\n").toByteArray(Charsets.UTF_8))
        val tree = ByteArrayOutputStream().run {
            write("100644 event.json\u0000".toByteArray(Charsets.UTF_8))
            write(blob)
            toByteArray()
        }
        val treeId = objectHash("tree", tree).hex()
        val parent = if (position == 0L) "" else "parent ${head.readText().trim()}\n"
        val person = "AppBot Local Archive <appbot@localhost> ${whenMs / 1000} +0000"
        val commit = "tree $treeId\n${parent}author $person\ncommitter $person\n\narchive event $sequence\n"
        val id = objectHash("commit", commit.toByteArray(Charsets.UTF_8)).hex()
        atomic(head, "$id\n".toByteArray(Charsets.UTF_8))
    }

    private fun objectHash(kind: String, body: ByteArray): ByteArray {
        val header = "$kind ${body.size}\u0000".toByteArray(Charsets.US_ASCII)
        // Git object identifiers are defined by its repository format; this is not an auth check.
        val id = MessageDigest.getInstance("SHA-1").apply { update(header) }.digest(body)
        val name = id.hex()
        val objectFile = File(dir, "objects/${name.take(2)}/${name.drop(2)}")
        if (!objectFile.exists()) {
            val data = ByteArrayOutputStream()
            DeflaterOutputStream(data).use { it.write(header); it.write(body) }
            atomic(objectFile, data.toByteArray())
        }
        return id
    }

    private fun atomic(path: File, bytes: ByteArray) {
        val parent = checkNotNull(path.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        val temp = File.createTempFile(".archive-", ".tmp", parent)
        try {
            FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
            Files.move(temp.toPath(), path.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
