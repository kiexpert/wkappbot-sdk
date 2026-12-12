package kr.kivilab.appbot.bell

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

internal class WkSigGrant(val origin: String, val pairing: String, val bearer: String, val key: ByteArray) {
    companion object {
        internal fun validated(origin: String, pairing: String, bearer: String, key: ByteArray): WkSigGrant? {
            if (key.size != 32 || !pairing.matches(Regex("[A-Za-z0-9_-]{1,128}")) ||
                !bearer.matches(Regex("[A-Za-z0-9._~+/=-]{1,2048}")) ||
                runCatching { WkSigBellHttpsTransport(origin) { bearer } }.isFailure) return null
            return WkSigGrant(origin, pairing, bearer, key)
        }
    }
}

/** One optional grant, device-only and unavailable to MCP or Android backup. */
internal class WkSigSavedGrant(ctx: Context) {
    private val path = File(ctx.noBackupFilesDir, "wksig-connection-v1")
    private val data = AtomicFile(path)

    fun exists(): Boolean = path.isFile || File(path.path + ".bak").isFile

    fun load(): WkSigGrant? = synchronized(lock) {
        if (!exists()) return@synchronized null
        val record = data.openRead().use { input ->
            val size = input.channel.size()
            if (size !in 30..MAX_RECORD) return@synchronized null
            val bytes = ByteArray(size.toInt())
            java.io.DataInputStream(input).readFully(bytes)
            if (input.read() != -1) return@synchronized null
            bytes
        }
        if (record[0] != 1.toByte()) return@synchronized null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, existingKey() ?: return@synchronized null,
            GCMParameterSpec(128, record.copyOfRange(1, 13)))
        cipher.updateAAD(aad)
        val clear = cipher.doFinal(record, 13, record.size - 13)
        try {
            val payload = JSONObject(clear.toString(Charsets.UTF_8))
            val key = Base64.getUrlDecoder().decode(payload.getString("key"))
            WkSigGrant.validated(payload.getString("origin"), payload.getString("pairing"),
                payload.getString("bearer"), key).also { if (it == null) key.fill(0) }
        } finally { clear.fill(0) }
    }

    fun save(grant: WkSigGrant) = synchronized(lock) {
        val clear = JSONObject().put("origin", grant.origin).put("pairing", grant.pairing)
            .put("bearer", grant.bearer).put("key", Base64.getUrlEncoder().withoutPadding().encodeToString(grant.key))
            .toString().toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, existingKey() ?: createKey())
            check(cipher.iv.size == 12)
            cipher.updateAAD(aad)
            val encrypted = cipher.doFinal(clear)
            require(13L + encrypted.size <= MAX_RECORD)
            val file = data.startWrite()
            try {
                file.write(byteArrayOf(1))
                file.write(cipher.iv)
                file.write(encrypted)
                data.finishWrite(file)
            } catch (e: Exception) {
                data.failWrite(file)
                throw e
            }
        } finally { clear.fill(0) }
    }

    /** Deleting both the ciphertext and key is limited to the one WKAppBot WkSig connection. */
    fun forget() = synchronized(lock) {
        data.delete()
        keyStore().deleteEntry(ALIAS)
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun existingKey(): SecretKey? = keyStore().getKey(ALIAS, null) as? SecretKey
    private fun createKey(): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()

    private companion object {
        val lock = Any()
        val aad = "kr.kivilab.appbot/wksig-connection-v1".toByteArray(Charsets.UTF_8)
        const val ALIAS = "wkappbot.wksig.connection.v1"
        const val MAX_RECORD = 4096L
    }
}
