package kr.kivilab.appbot.ui.recognizerdata

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest

/** A signer authenticates data, but does not establish decoder compatibility/recognition quality.
 * This initial policy allows only exact known current artifacts. New manifests cannot silently promote new models,
 * review encodings or tuning until a separately reviewed validator exists. */
internal class ApprovedRecognizerFormats(
    entries: Map<Kind, Entry>,
    private val validateRank: (Path) -> Boolean,
    private val validateLexicon: (Path) -> Boolean,
    private val allowSignedRankRevision: Boolean = false,
    /** Closed-schema validator for the signed engine policy JSON; false by default (fail closed). */
    private val validatePolicy: (Path) -> Boolean = { false },
    /** Kinds admissible only through a signed manifest (no baseline entry), e.g. the engine policy. */
    private val extraAllowed: Set<Kind> = emptySet(),
) {
    private val approved = entries.toMap()
    fun allowed(): Set<Kind> = approved.keys + extraAllowed
    fun validates(kind: Kind, path: Path): Boolean = expectedDataOrNull {
        val e = approved[kind]
        if (e == null) {
            require(kind == Kind.RANK15_POLICY && allowSignedRankRevision && kind in extraAllowed)
            require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) in 1L..Kind.RANK15_POLICY.capBytes)
            return validatePolicy(path)
        }
        require(e.kind == kind && Files.isRegularFile(path, NOFOLLOW_LINKS))
        if (allowSignedRankRevision && kind == Kind.RANK15_POLICY) return validatePolicy(path)
        if (allowSignedRankRevision && kind in setOf(Kind.RANK15_BANK,Kind.RANK15_INDEX))
            return Files.size(path) in 1..(if (kind == Kind.RANK15_BANK) 12L + 4770L * 264L else 4096L) // required group validator below owns exact grammar
        require(Files.size(path) == e.size)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
            var left = e.size
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                require(n > 0); left -= n; digest.update(buffer, 0, n)
            }
            require(input.read() == -1)
        }
        require(digest.digest().joinToString("") { "%02x".format(it) } == e.sha256)
        when(kind) {
            Kind.RANK15_BANK -> validateRank(path)
            Kind.LEXICON -> validateLexicon(path)
            Kind.TUNING -> false // no installed bounded tuning schema/consumer
            Kind.RANK15_POLICY -> validatePolicy(path)
            else -> true // bit-exact existing app-pinned model/index; no novel format admitted
        }
    } ?: false
}
