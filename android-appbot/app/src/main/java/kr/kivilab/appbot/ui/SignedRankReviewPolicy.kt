package kr.kivilab.appbot.ui

import kr.kivilab.appbot.ui.recognizerdata.Entry
import kr.kivilab.appbot.ui.recognizerdata.Kind
import kr.kivilab.appbot.ui.recognizerdata.Manifest
import kr.kivilab.appbot.ui.recognizerdata.expectedDataOrNull
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Recognized v2 rank bank grammar, exact label map and explicit candidate-only index.
 * Signed new acoustic vectors may change; identifiers, label scope and admission stay unchanged.
 * The caller must also enforce verified manifest, file size/hash and release authorization. */
internal class SignedRankReviewPolicy(private val baseline: () -> Rank15PublicCandidateBundle?) {
    fun validates(manifest: Manifest, directory: Path): Boolean {
        val entry = manifest.entries.singleOrNull { it.kind == Kind.RANK15_BANK } ?: return true
        val index = manifest.entries.singleOrNull { it.kind == Kind.RANK15_INDEX } ?: return false
        val indexPath = directory.resolve(index.kind.filename)
        val bank = directory.resolve(entry.kind.filename)
        return expectedDataOrNull {
            require(Files.isRegularFile(indexPath, NOFOLLOW_LINKS) && Files.size(indexPath) == index.size)
            val expected = expectedIndex(entry)
            // Known legacy index is accepted only with its exact baked bank pair. New index must be canonical exact JSON.
            val legacy = entry.sha256 == "ab14ad0673471860cfe3d8a05a308ab31f76e8392677b2038e47f69fd7c0a1ff" &&
                index.sha256 == "835e41c89e080f1cc7ca25164add6e79eedd6992c59633df6dbfbd6356c5e9ed"
            if (!legacy) {
                require(index.size == expected.size.toLong())
                require(Files.readAllBytes(indexPath).contentEquals(expected))
            }
            val candidate = load(entry,bank) ?: return false
            val old = baseline() ?: return false
            candidate.sameReviewLabels(old) && candidate.labelCount == 619 && candidate.observationCount == 4770
        } ?: false
    }

    fun load(entry: Entry, path: Path): Rank15PublicCandidateBundle? {
        if (entry.kind != Kind.RANK15_BANK || entry.size !in 12..(12 + 4770L * 264) ||
            !Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        return Rank15PublicCandidateBundle.loadSignedReview(Files.newInputStream(path, NOFOLLOW_LINKS),
            entry.size.toInt(), entry.sha256)
    }

    companion object {
        /** Exact canonical JSON, no user fields, arbitrary SQL, source URLs or auto-accept. */
        fun expectedIndex(bank: Entry): ByteArray =
            """{"schema":"WK15CAN2","scope":"SYNTHETIC_CANDIDATE_ONLY","auto_accept":0,"labels":619,"observations":4770,"sha256":"${bank.sha256}","size":${bank.size}}""".toByteArray(Charsets.US_ASCII)
    }
}
