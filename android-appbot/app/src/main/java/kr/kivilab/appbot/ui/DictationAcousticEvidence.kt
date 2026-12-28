package kr.kivilab.appbot.ui

/** Presentation of the existing single-channel PCM shorthand, not a localization model.
 * The producer's glyphs encode measured mean absolute amplitude and crossing density.
 * We display only the amplitude bin, in chronological order; no speaker, range, direction,
 * confidence or XY/XYZ coordinates can be inferred from this interface. */
internal object DictationAcousticEvidence {
    const val MAX_CELLS = 12
    private const val MAX_GLYPHS = 181
    private const val MAX_UNCHANGED_MS = 500L

    enum class Space { UNRESOLVED_MONO }
    data class View(val levels: List<Int>) {
        val space: Space get() = Space.UNRESOLVED_MONO
    }

    private fun strength(glyph: Char): Int? = when (glyph) {
        '·' -> 0
        '▁', '⠁' -> 1
        '▂', '⠃' -> 2
        '▃', '⠇' -> 3
        '▄', '⡇' -> 4
        else -> null
    }

    /** Only actual recent worker progress. Decode progress may contain an old retained
     * utterance, so never use it for a live-looking visual. Near-silent tail hides the graph. */
    fun project(progress: DictationLiveProgress?): View? {
        if (progress == null || progress.stage == DictationLiveProgress.Stage.DECODING) return null
        val glyphs = progress.shorthand
        if (glyphs.length !in 1..MAX_GLYPHS || glyphs.last() == '·') return null
        if (glyphs.any { strength(it) == null }) return null
        return View(glyphs.takeLast(MAX_CELLS).map { strength(it)!! })
    }

    /** UI-owned freshness bound, clocks supplied by the existing poll. A repeated identical
     * snapshot does not prove new capture: hide it after 500ms rather than invent motion.
     * This is time since observed progress change, not a microphone timestamp. Stable
     * repeated glyphs may conservatively disappear; no extra capture/storage or polling. */
    class Observer {
        private var lastProgress: DictationLiveProgress? = null
        private var changedAt = 0L
        private var lastTime = -1L

        fun observe(progress: DictationLiveProgress?, elapsedMs: Long): View? {
            if (elapsedMs < 0 || elapsedMs < lastTime) {
                lastProgress = null
                lastTime = elapsedMs
                return null
            }
            lastTime = elapsedMs
            val view = project(progress)
            if (view == null) {
                lastProgress = null
                return null
            }
            if (lastProgress != progress) {
                lastProgress = progress
                changedAt = elapsedMs
            }
            return view.takeIf { elapsedMs - changedAt <= MAX_UNCHANGED_MS }
        }
    }
}
