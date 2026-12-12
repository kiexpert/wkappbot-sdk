package kr.kivilab.appbot.bell

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Wire envelope v1 from the WkSig spec. No key, plaintext, or exception details are logged. */
internal object WkSigBellEnvelope {
    private const val HEADER = 1 + 8 + 12
    private const val MIN_ENVELOPE = HEADER + 16 + 2
    private const val MAX_DECODED = 12288
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()
    private val random = SecureRandom()

    internal class InvalidEnvelope : IllegalArgumentException("invalid_envelope")

    fun seal(key: ByteArray, to: String, from: String, kind: String, utf8Json: String): String =
        sealWithNonce(key, to, from, kind, utf8Json, ByteArray(12).also(random::nextBytes))

    /** Deterministic for the published synthetic vector only; callers use seal() above. */
    internal fun sealWithNonce(key: ByteArray, to: String, from: String, kind: String,
                               utf8Json: String, nonce: ByteArray): String = checked {
        require(nonce.size == 12 && key.size == 32)
        val plain = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .encode(java.nio.CharBuffer.wrap(utf8Json))
        require(plain.remaining() in 2..(MAX_DECODED - HEADER - 16))
        val bytes = ByteArray(plain.remaining()).also(plain::get)
        try {
            val encrypted = cipher(Cipher.ENCRYPT_MODE, key, nonce, aad(to, from, kind)).doFinal(bytes)
            val msg = ByteBuffer.allocate(HEADER + encrypted.size)
            msg.put(1.toByte()).put(keyId(key)).put(nonce).put(encrypted)
            encoder.encodeToString(msg.array())
        } finally {
            bytes.fill(0)
        }
    }

    /** Untrusted key hint only; open() authenticates the actual envelope and route. */
    fun peekKeyId(envelope: String): String = checked {
        require(envelope.matches(Regex("[A-Za-z0-9_-]{1,16384}")))
        val packet = decoder.decode(envelope)
        require(packet.size in MIN_ENVELOPE..MAX_DECODED && packet[0] == 1.toByte())
        packet.copyOfRange(1, 9).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun open(key: ByteArray, to: String, from: String, kind: String, envelope: String): String = checked {
        require(key.size == 32 && envelope.matches(Regex("[A-Za-z0-9_-]{1,16384}")))
        val packet = decoder.decode(envelope)
        require(packet.size in MIN_ENVELOPE..MAX_DECODED && packet[0] == 1.toByte())
        require(encoder.encodeToString(packet) == envelope)
        require(MessageDigest.isEqual(packet.copyOfRange(1, 9), keyId(key)))
        val nonce = packet.copyOfRange(9, HEADER)
        val plain = cipher(Cipher.DECRYPT_MODE, key, nonce, aad(to, from, kind))
            .doFinal(packet, HEADER, packet.size - HEADER)
        try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(plain)).toString()
        } finally {
            plain.fill(0)
        }
    }

    private fun keyId(key: ByteArray) = MessageDigest.getInstance("SHA-256").digest(key).copyOf(8)
    private fun aad(to: String, from: String, kind: String): ByteArray {
        require(to.matches(Regex("[A-Za-z0-9_-]{1,128}")) && from.matches(Regex("[A-Za-z0-9_-]{1,128}")))
        require(kind.matches(Regex("[a-z0-9][a-z0-9_.:-]{0,47}")))
        return "wksig-bell/1|to=$to|from=$from|kind=$kind".toByteArray(Charsets.UTF_8)
    }
    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(aad)
        }

    private inline fun <T> checked(block: () -> T): T = try {
        block()
    } catch (_: GeneralSecurityException) {
        throw InvalidEnvelope()
    } catch (_: IllegalArgumentException) {
        throw InvalidEnvelope()
    } catch (_: java.nio.charset.CharacterCodingException) {
        throw InvalidEnvelope()
    }
}
