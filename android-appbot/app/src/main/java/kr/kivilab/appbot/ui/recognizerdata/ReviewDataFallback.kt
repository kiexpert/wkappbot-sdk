package kr.kivilab.appbot.ui.recognizerdata

import java.io.IOException
import java.io.InterruptedIOException
import java.security.GeneralSecurityException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileLockInterruptionException
import java.nio.BufferUnderflowException
import java.util.concurrent.CancellationException

/** Explicit review-only data lookup. Unsupported storage/format or denied access
 * falls back to actual bundled reader. Do not mask cancellation or VM errors. */
internal object ReviewDataFallback {
    fun <T : Any> load(approvedOverlay: Boolean, overlay: () -> T?, legacy: () -> T?): T? =
        (if (approvedOverlay) guarded(overlay) else null) ?: guarded(legacy)

    internal inline fun <T> guarded(read: () -> T?): T? = expectedDataOrNull(read)
}

/** Expected data/storage failures only. Cancellation, interruption, programmer
 * errors outside this format contract and every Error remain observable. */
internal fun expectedDataFailure(failure: Exception): Boolean = when (failure) {
    is CancellationException, is ClosedByInterruptException, is FileLockInterruptionException,
    is InterruptedIOException -> false
    is IOException, is GeneralSecurityException, is SecurityException,
    is IllegalArgumentException, is IllegalStateException,
    is UnsupportedOperationException, is BufferUnderflowException -> true
    else -> false
}
internal inline fun <T> expectedDataOrNull(read: () -> T?): T? = try {
    read()
} catch (failure: Exception) {
    if (!expectedDataFailure(failure)) throw failure
    null
}
