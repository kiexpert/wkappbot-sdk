package kr.kivilab.appbot.ui

/**
 * Presentation-only state for an active, owner-authorized local dictation session.
 * The hypothesis is immediately visible but non-interactive. Only the common
 * prefix of two distinct updates is emphasized. Comparison does not finalize
 * or persist anything: even the emphasized prefix can retract.
 */
internal class LocalCaptionPreview {
    data class View(val stable: String, val tentative: String, val words: List<LiveWord> = emptyList())

    private var routeEpoch = -1L
    private var enabled = false
    private var sequence = -1L
    private var previous = emptyList<String>()
    private var rendered: View? = null

    /** A monotonic route epoch changes for a new window, capture restart, or audio route discontinuity. */
    @Synchronized fun start(epoch: Long): Boolean {
        if (epoch < 0 || epoch <= routeEpoch) return false
        routeEpoch = epoch
        enabled = true
        sequence = -1L
        previous = emptyList()
        rendered = null
        return true
    }

    /** Mute, focus-policy loss, Stop, or final delivery clears all preview text for this epoch. */
    @Synchronized fun clear(epoch: Long) {
        if (epoch != routeEpoch) return
        enabled = false
        previous = emptyList()
        rendered = null
    }

    /** Finish or discard the current utterance without granting a new audio route. */
    @Synchronized fun resetUtterance(epoch: Long) {
        if (!enabled || epoch != routeEpoch) return
        sequence = -1L
        previous = emptyList()
        rendered = null
    }

    /** Each sequence identifies a new audio-backed decoder update, never a duplicated UI render. */
    @Synchronized fun update(epoch: Long, step: Long, hypothesis: String, live: List<LiveWord> = emptyList()): View? {
        if (!enabled || epoch != routeEpoch || step < 0 || step <= sequence) return null
        sequence = step
        // Suppress an unbounded pathological preview, not the archived ASR result.
        // Streamed words are never cut or dropped for length: the owner keeps every word of the current speech.
        if (hypothesis.isBlank() || (live.isEmpty() && hypothesis.length > MAX_PREVIEW_CHARS) || hypothesis.any {
                it.isISOControl() && it != '\n' && it != '\t'
            }
        ) {
            previous = emptyList()
            rendered = null
            return null
        }
        if (live.isNotEmpty()) {
            // Streaming words carry their own stability; [hypothesis] is those words joined by single spaces.
            previous = emptyList()
            val split = live.takeWhile { it.stable }.joinToString(" ") { it.text }.length
            return View(hypothesis.substring(0, split), hypothesis.substring(split), live).also { rendered = it }
        }
        val units = UNIT.findAll(hypothesis).toList()
        val words = units.map { it.value }
        val shared = words.zip(previous).takeWhile { (now, before) -> now == before }.size
        val split = if (shared == 0) 0 else units[shared - 1].range.last + 1
        previous = words
        return View(hypothesis.substring(0, split), hypothesis.substring(split)).also { rendered = it }
    }

    @Synchronized fun current(): View? = rendered

    companion object {
        private const val MAX_PREVIEW_CHARS = 1600
        // Preserve original text, casing and spacing. Latin words are never emphasized halfway.
        private val UNIT = Regex("[가-힣]|(?:(?![가-힣])[\\p{L}\\p{N}])+(?:['-](?:(?![가-힣])[\\p{L}\\p{N}])+)*|[^\\s]")
    }
}
