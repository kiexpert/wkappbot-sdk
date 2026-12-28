package kr.kivilab.appbot.ui.recognizerdata

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.DataInputStream
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature

/** A closed data-only protocol; no arbitrary filenames, URLs, class names or executables. */
internal enum class Kind(val filename: String, val capBytes: Long) {
    VAD("vad.model", 8_000_000), ASR("asr.model", 600_000_000),
    STREAM_ENCODER("encoder.onnx", 300_000_000), STREAM_DECODER("decoder.onnx", 30_000_000),
    STREAM_JOINER("joiner.onnx", 30_000_000), STREAM_TOKENS("tokens.txt", 2_000_000),
    RANK15_BANK("rank15.bin", 200_000_000), RANK15_INDEX("rank15-index.json", 4_000_000),
    LEXICON("lexicon.sqlite", 200_000_000), TUNING("tuning.bin", 128_000),
    /** Signed, closed-schema engine policy JSON (Rank15EnginePolicy); never executable. */
    RANK15_POLICY("rank15-policy.json", 128_000),
}
internal data class Entry(val kind: Kind, val size: Long, val sha256: String)
internal data class Manifest(val version: Long, val schema: Int, val engineApi: Int, val entries: List<Entry>) {
    companion object {
        fun parse(bytes: ByteArray): Manifest = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            require(bytes.size <= 4096 && input.readUTF() == "WKAPPBOT_RECOGNIZER_DATA_V1")
            val version = input.readLong(); val schema = input.readInt(); val api = input.readInt()
            val count = input.readInt(); require(count in 1..Kind.entries.size)
            val entries = List(count) { Entry(Kind.valueOf(input.readUTF()), input.readLong(), input.readUTF()) }
            val m = Manifest(version, schema, api, entries)
            require(input.read() == -1 && m.canonical().contentEquals(bytes))
            m
        }
    }
    fun canonical(): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { out ->
            out.writeUTF("WKAPPBOT_RECOGNIZER_DATA_V1")
            out.writeLong(version); out.writeInt(schema); out.writeInt(engineApi)
            out.writeInt(entries.size)
            entries.forEach { e -> out.writeUTF(e.kind.name); out.writeLong(e.size); out.writeUTF(e.sha256) }
        }
        bytes.toByteArray()
    }
}
internal class ManifestTrust(
    private val trustedKey: PublicKey, private val schema: Int, private val engineApi: Int,
    private val allowed: Set<Kind>, private val maxBytes: Long,
) {
    fun verify(manifest: Manifest, signature: ByteArray): Boolean = expectedDataOrNull {
        val entries = manifest.entries
        require(manifest.version > 0 && manifest.schema == schema && manifest.engineApi == engineApi)
        require(entries.isNotEmpty() && entries.size <= Kind.entries.size)
        require(entries.map { it.kind }.distinct().size == entries.size)
        require(entries.map { it.kind.ordinal }.zipWithNext().all { (a,b) -> a < b })
        require(entries.all { it.kind in allowed && it.size in 1..it.kind.capBytes &&
            it.sha256.matches(Regex("[a-f0-9]{64}")) })
        require(entries.sumOf { it.size } <= maxBytes)
        val stream = setOf(Kind.STREAM_ENCODER, Kind.STREAM_DECODER, Kind.STREAM_JOINER, Kind.STREAM_TOKENS)
        val present = entries.map { it.kind }.toSet()
        require(present.intersect(stream).isEmpty() || present.containsAll(stream))
        val canonical = setOf(Kind.RANK15_BANK, Kind.RANK15_INDEX)
        require(present.intersect(canonical).isEmpty() || present.containsAll(canonical))
        // A policy only ships beside the coherent rank pair; a legacy bundle without a policy stays valid.
        require(!present.contains(Kind.RANK15_POLICY) || present.containsAll(canonical))
        val endpoint = setOf(Kind.VAD, Kind.ASR)
        require(present.intersect(endpoint).isEmpty() || present.containsAll(endpoint))
        require(signature.size in 8..144)
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(trustedKey); update(manifest.canonical()); verify(signature)
        }
    } ?: false
}
internal fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    .joinToString("") { "%02x".format(it) }
