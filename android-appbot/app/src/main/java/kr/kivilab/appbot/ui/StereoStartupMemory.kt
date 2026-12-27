package kr.kivilab.appbot.ui

/**
 * What this app process already learned about stereo startup, so a phone that is always rejected does not pay for the
 * same waiting and sampling before every dictation. Memory only; it never admits or refuses stereo.
 */
internal class StereoStartupMemory {
    /** Figures from the one extra sample, and the audio source they were measured on. */
    data class Sample(val signal: StereoCaptureContract.Signal, val source: String)
    private var sampleTaken = false
    private var sample: Sample? = null
    private var devices: String? = null
    private var rejectedOn: String? = null

    /** The current input devices. A change forgets the mapping rejection and the figures measured on the old set. */
    @Synchronized fun observeDevices(current: String?) {
        if (current != null && devices != null && current != devices) { rejectedOn = null; sample = null }
        devices = current
    }

    /** True once per process: the caller may spend the extra reads on a rejected recorder. */
    @Synchronized fun claimSample(): Boolean = !sampleTaken.also { sampleTaken = true }

    @Synchronized fun keep(measured: Sample) { sample = measured }
    @Synchronized fun kept(): Sample? = sample

    @Synchronized fun mappingRejected() { rejectedOn = devices }

    /** Startup probes: the long wait, unless these same devices were already rejected for their mapping. */
    @Synchronized fun startupProbes(): Int =
        if (rejectedOn != null && rejectedOn == devices) SHORT_PROBES else StereoCaptureContract.STARTUP_PROBES

    companion object {
        const val SHORT_PROBES = 5
        val process = StereoStartupMemory()

        /** Identity of an input set, from platform device ids and types; null when it could not be listed. */
        fun deviceKey(inputs: List<Pair<Int, Int>>?): String? =
            inputs?.sortedBy { it.first }?.joinToString(",") { "${it.first}:${it.second}" }
    }
}
