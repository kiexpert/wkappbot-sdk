package kr.kivilab.appbot.ui

/** Verified logical capture channels, not calibrated physical positions or speaker identities. */
internal object StereoCaptureContract {
    const val RATE = 16_000
    const val FRAME = 320
    data class Channel(val index: Int, val direct: Boolean)
    data class Mic(val id: Int, val description: String, val mapping: List<Channel>)
    data class DirectRoute(val device: Int, val channel0: Int, val channel1: Int,
        val description0: String, val description1: String)

    fun verify(rate: Int, pcm16: Boolean, channels: Int, device: Int?, silenced: Boolean,
        mics: List<Mic>): DirectRoute? {
        if (rate != RATE || !pcm16 || channels != 2 || device == null ||
            device <= 0 || silenced || mics.size != 2) return null
        if (mics.any { it.id <= 0 || it.description.isBlank() || it.mapping.size != 1 ||
                !it.mapping.single().direct || it.mapping.single().index !in 0..1 }) return null
        if (mics[0].id == mics[1].id || mics[0].description == mics[1].description ||
            mics[0].mapping.single().index == mics[1].mapping.single().index) return null
        val ordered = mics.sortedBy { it.mapping.single().index }
        return DirectRoute(device, ordered[0].id, ordered[1].id, ordered[0].description, ordered[1].description)
    }

    fun <T : Any> open(trial: Boolean, stereo: () -> T?, verify: (T) -> DirectRoute?,
        close: (T) -> Unit, mono: () -> T?): Pair<T, DirectRoute?>? {
        if (trial) {
            val candidate = stereo()
            if (candidate != null) {
                val route = try { verify(candidate) } catch (_: RuntimeException) { null }
                if (route != null) return candidate to route
                close(candidate)
            }
        }
        return mono()?.let { it to null }
    }

    /** Bounded interleaved scratch, wiped for every read. Only logical channel 0 reaches
     * the single existing ASR. This is not proven equivalent to platform mono mixing. */
    class Reader {
        private val scratch = ShortArray(FRAME * 2)
        fun read(out: ShortArray, expected: DirectRoute, current: () -> DirectRoute?,
            authorized: () -> Boolean, pull: (ShortArray, Int) -> Int): Int? {
            var passed = false
            try {
                if (!authorized() || current() != expected || !authorized()) return null
                val limit = minOf(out.size, FRAME) * 2
                val count = pull(scratch, limit)
                if (count < 0 || count > limit || count % 2 != 0 ||
                    !authorized() || current() != expected || !authorized()) return null
                val frames = count / 2
                for (i in 0 until frames) out[i] = scratch[2 * i]
                passed = authorized()
                return frames.takeIf { passed }
            } catch (_: RuntimeException) {
                return null
            } finally {
                scratch.fill(0)
                if (!passed) out.fill(0)
            }
        }
    }
}
