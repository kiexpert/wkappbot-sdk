package kr.kivilab.appbot

/** A matching package on another display is not evidence that the requested display is ready. */
internal fun awaitKakaoDisplay(
    requested: Int,
    attempts: Int,
    pause: () -> Unit,
    exposedDisplays: () -> Set<Int>,
): Set<Int> {
    var last = emptySet<Int>()
    repeat(attempts) {
        pause()
        last = exposedDisplays()
        if (requested in last) return last
    }
    return last
}
