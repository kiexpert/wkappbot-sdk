package kr.kivilab.appbot.ui

/** Read-only projection from a saved, finalized row; never takes a preview hypothesis. */
@ConsistentCopyVisibility
internal data class HomeDictationPeek private constructor(
    val phase: Phase,
    val latest: String? = null,
) {
    enum class Phase { Loading, Empty, Final, Unavailable }

    companion object {
        fun initial(visible: Boolean) = HomeDictationPeek(if (visible) Phase.Loading else Phase.Empty)

        fun resolved(visible: Boolean, latestFinal: String?, failed: Boolean = false): HomeDictationPeek {
            if (!visible) return initial(false)
            if (failed) return HomeDictationPeek(Phase.Unavailable)
            val exact = latestFinal?.trim()?.takeUnless(String::isEmpty) ?: return HomeDictationPeek(Phase.Empty)
            return HomeDictationPeek(Phase.Final, trimForPreview(exact))
        }

        private fun trimForPreview(text: String): String {
            val codePoints = text.codePointCount(0, text.length)
            if (codePoints <= 160) return text
            return text.substring(0, text.offsetByCodePoints(0, 160)).trimEnd() + "…"
        }
    }
}

/** One-line summaries are only for recoverable/routine notices and normal text scaling. */
internal fun useCompactNotificationLine(state: String, fontScale: Float): Boolean =
    fontScale.isFinite() && fontScale in 0.5f..1.15f && (state == "queued" || state == "delivered")
