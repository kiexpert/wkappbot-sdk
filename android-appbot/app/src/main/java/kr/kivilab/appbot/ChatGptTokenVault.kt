package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The owner's ChatGPT plan sign-in, kept as one AES-GCM file. [key] comes from the Android keystore on the phone and never leaves it.
 * A missing, damaged or foreign file means "not signed in"; no message here ever carries a token.
 */
internal class ChatGptTokenVault(
    private val file: File,
    private val key: () -> SecretKey
) : ChatGptTokenStore {

    override fun load(): ChatGptToken? = synchronized(LOCK) {
        try {
            val all = file.readBytes()
            val ivSize = all[0].toInt()
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, all, 1, ivSize))
            val o = JSONObject(String(cipher.doFinal(all, 1 + ivSize, all.size - 1 - ivSize), Charsets.UTF_8))
            val scopes = o.getJSONArray("scopes")
            ChatGptToken(
                o.getString("client"),
                o.getString("access"),
                o.getString("refresh"),
                o.getString("id"),
                o.getLong("expires"),
                (0 until scopes.length()).map { scopes.getString(it) }.toSet()
            )
        } catch (_: Exception) {
            null
        }
    }

    override fun save(token: ChatGptToken) {
        synchronized(LOCK) {
            val plain = JSONObject()
                .put("client", token.clientId)
                .put("access", token.accessToken)
                .put("refresh", token.refreshToken)
                .put("id", token.idToken)
                .put("expires", token.expiresAtMillis)
                .put("scopes", JSONArray(token.scopes.toList()))
                .toString().toByteArray(Charsets.UTF_8)
            // The keystore picks the nonce itself, so the cipher is started without one.
            val cipher = Cipher.getInstance(CIPHER).apply { init(Cipher.ENCRYPT_MODE, key()) }
            val sealed = cipher.doFinal(plain)
            file.parentFile?.mkdirs()
            val next = File(file.path + ".new")
            next.writeBytes(byteArrayOf(cipher.iv.size.toByte()) + cipher.iv + sealed)
            if (!next.renameTo(file)) {
                next.delete()
                throw IllegalStateException("the ChatGPT plan sign-in could not be saved")
            }
        }
    }

    fun clear() {
        synchronized(LOCK) { file.delete() }
    }

    private companion object {
        const val CIPHER = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
        /** App-wide: a vault object is built per call. */
        val LOCK = Any()
    }
}
