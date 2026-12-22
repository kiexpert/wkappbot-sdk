package kr.kivilab.appbot.ui

/** Worker-only, synchronous and non-retaining. Borrowed PCM is overwritten on return.
 * Logical channel indices are not calibrated physical left/right, nor speaker identities. */
internal interface StereoPcmObserver {
    fun onFrames(interleaved: ShortArray, frames: Int)
    fun onDiscontinuity()
}

internal object StereoCaptureContract {
    const val RATE = 16_000
    const val FRAME = 320
    data class Channel(val index: Int, val direct: Boolean)
    data class Mic(val id: Int, val description: String, val mapping: List<Channel>)
    data class DirectRoute(val routedDevice: Int, val channel0: Int, val channel1: Int,
                           val description0: String, val description1: String)

    /** Deliberately conservative: do not guess when HAL IDs or mapping are ambiguous. */
    fun verify(sampleRate: Int, pcm16: Boolean, channels: Int, routedDevice: Int?,
               silenced: Boolean, mics: List<Mic>): DirectRoute? {
        if (sampleRate != RATE || !pcm16 || channels != 2 || routedDevice == null ||
            routedDevice <= 0 || silenced || mics.size != 2) return null
        if (mics.any { it.id <= 0 || it.description.isBlank() || it.mapping.size != 1 ||
                !it.mapping.single().direct || it.mapping.single().index !in 0..1 }) return null
        if (mics[0].id == mics[1].id || mics[0].description == mics[1].description ||
            mics[0].mapping.single().index == mics[1].mapping.single().index) return null
        val ordered = mics.sortedBy { it.mapping.single().index }
        return DirectRoute(routedDevice, ordered[0].id, ordered[1].id,
            ordered[0].description, ordered[1].description)
    }

    /** Generic acquisition policy: no consumer means no stereo probe at all. */
    fun <T : Any> preferStereo(observer: StereoPcmObserver?, openStereo: () -> T?,
                                verify: (T) -> DirectRoute?, close: (T) -> Unit,
                                openMono: () -> T?): Pair<T, DirectRoute?>? {
        if (observer != null) {
            val candidate = openStereo()
            if (candidate != null) {
                val route = try { verify(candidate) } catch (_: RuntimeException) { null }
                if (route != null) return candidate to route
                close(candidate)
            }
            try { observer.onDiscontinuity() } catch (_: RuntimeException) {}
        }
        return openMono()?.let { it to null }
    }

    /** Bounded interleaved side channel. No data retained or emitted on a failed route check.
     * ASR stays single-channel and uses channel 0; averaging could cancel anti-phase speech. */
    class Reader(private val observer: StereoPcmObserver) {
        private val scratch = ShortArray(FRAME * 2)

        fun read(out: ShortArray, expected: DirectRoute, currentRoute: () -> DirectRoute?,
                 authorized: () -> Boolean, pull: (ShortArray, Int) -> Int): Int? {
            var passed = false
            try {
                if (!authorized() || currentRoute() != expected || !authorized()) return null
                val max = minOf(out.size, FRAME) * 2
                val count = pull(scratch, max)
                if (count < 0 || count > max || count % 2 != 0 ||
                    !authorized() || currentRoute() != expected || !authorized()) return null
                if (count == 0) {
                    passed = true
                    return 0
                }
                val frames = count / 2
                for (i in 0 until frames) out[i] = scratch[2 * i]
                observer.onFrames(scratch, frames)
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
