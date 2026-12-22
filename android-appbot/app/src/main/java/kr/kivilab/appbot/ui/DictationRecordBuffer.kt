package kr.kivilab.appbot.ui

/**
 * The decoder runs on the worker that reads the microphone, so audio spoken during a decode has to wait in the
 * AudioRecord buffer (platform memory only, gone when the recorder is released). Ask for 20 s of 16 kHz mono
 * 16-bit PCM; a platform that refuses it gets the previous small size, never no capture at all.
 */
internal object DictationRecordBuffer {
    const val BACKLOG_BYTES = 20 * 16_000 * 2
    private const val MINIMUM_BYTES = 1280

    fun sizes(platformMinimum: Int): List<Int> {
        val small = maxOf(platformMinimum, MINIMUM_BYTES)
        return listOf(maxOf(platformMinimum, BACKLOG_BYTES), small).distinct()
    }

    fun <T : Any> open(platformMinimum: Int, build: (Int) -> T?): T? =
        sizes(platformMinimum).firstNotNullOfOrNull(build)
}
