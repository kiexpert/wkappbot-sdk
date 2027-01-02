package kr.kivilab.appbot.ui

/**
 * Host-side contract for the pure-token wkhush syllable decoder engine.
 *
 * The caller (package loader / utterance decoder) only installs, verifies, calls and reports; the
 * gate score, DTW and gallery reading live in the private core library (`libwk_shorthand_jni.so`,
 * built from the pinned core commit). The JNI surface below is the whole contract:
 *
 * ```
 * abiVersion()                                              -> 1 (wkhush-decoder-abi/1)
 * create(gallery, configLine, expectedLabels, expectedRefs) -> handle | 0 (then lastError())
 * lastError()                                               -> fixed refusal code
 * smoke(handle, tokens, orthoCsv, expectText)               -> package smoke + host probe ok
 * decodeSpan(handle, codes, out)                            -> out[0] = syllable code point (0 none)
 *                                                              out[1] = bit0 exact, bit1 tied, bit2 decoded
 * close(handle)
 * ```
 *
 * With no native library (or an ABI other than 1) [NativeWkhushDecoderFactory] refuses with
 * `decoder_unavailable` / `decoder_abi_mismatch`; nothing falls back to another recognizer.
 */
internal interface WkhushDecoderEngine : AutoCloseable {
    /** One decoded span: [label] is a Hangul syllable or null (blank tie / rejected / no candidate). */
    data class SpanOutcome(val label: String?, val exact: Boolean, val topTied: Boolean) {
        val decoded: Boolean get() = label != null
    }

    /** Package-declared smoke decode AND the host-derived first-reference probe must both pass. */
    fun smoke(tokens: IntArray, ortho: List<String?>?, expectText: String): Boolean

    /** Decodes one syllable span (Rank15 codes). Never returns non-Hangul text. */
    fun decodeSpan(codes: IntArray): SpanOutcome

    override fun close()

    interface Factory {
        /** Opens a decoder over [gallery] bytes; refusals are [WkhushDecoderContract.Refusal]. */
        fun create(gallery: ByteArray, config: WkhushDecoderContract.Config, labels: Int, refs: Int): WkhushDecoderEngine
    }
}

/** JNI declaration paired with the private core library `wk_shorthand_jni`. */
internal object WkhushDecoderNative {
    @JvmStatic external fun abiVersion(): Int
    @JvmStatic external fun create(gallery: ByteArray, configLine: String, expectedLabels: Int, expectedRefs: Int): Long
    @JvmStatic external fun lastError(): String
    @JvmStatic external fun smoke(handle: Long, tokens: IntArray, orthoCsv: String, expectText: String): Boolean
    @JvmStatic external fun decodeSpan(handle: Long, codes: IntArray, out: LongArray): Boolean
    @JvmStatic external fun close(handle: Long)
}

/** Production factory: calls the private core's decoder through JNI. */
internal object NativeWkhushDecoderFactory : WkhushDecoderEngine.Factory {
    override fun create(gallery: ByteArray, config: WkhushDecoderContract.Config, labels: Int, refs: Int): WkhushDecoderEngine {
        val c = WkhushDecoderContract
        try {
            System.loadLibrary("wk_shorthand_jni")
        } catch (_: LinkageError) {
            c.refuse("decoder_unavailable")
        } catch (_: RuntimeException) {
            c.refuse("decoder_unavailable")
        }
        val version = try {
            WkhushDecoderNative.abiVersion()
        } catch (_: LinkageError) {
            c.refuse("decoder_unavailable")
        } catch (_: RuntimeException) {
            c.refuse("decoder_failed")
        }
        if (version != c.ABI_VERSION) c.refuse("decoder_abi_mismatch")
        val handle = try {
            WkhushDecoderNative.create(gallery, config.canonicalLine(), labels, refs)
        } catch (_: LinkageError) {
            c.refuse("decoder_unavailable")
        } catch (_: RuntimeException) {
            c.refuse("decoder_failed")
        } catch (_: OutOfMemoryError) {
            // The JNI copy of an 8 MiB gallery can fail on a starved heap: refuse, do not crash.
            c.refuse("decoder_failed")
        }
        if (handle == 0L) {
            val code = try { WkhushDecoderNative.lastError() } catch (_: LinkageError) { "" } catch (_: RuntimeException) { "" }
            c.refuse(code.ifBlank { "decoder_failed" })
        }
        return NativeEngine(handle)
    }

    private class NativeEngine(private var handle: Long) : WkhushDecoderEngine {
        override fun smoke(tokens: IntArray, ortho: List<String?>?, expectText: String): Boolean {
            if (handle == 0L) return false
            val csv = ortho?.joinToString(",") { it ?: "" } ?: ""
            return try {
                WkhushDecoderNative.smoke(handle, tokens, csv, expectText)
            } catch (_: LinkageError) {
                false
            } catch (_: RuntimeException) {
                false
            }
        }

        override fun decodeSpan(codes: IntArray): WkhushDecoderEngine.SpanOutcome {
            if (handle == 0L) return WkhushDecoderEngine.SpanOutcome(null, false, false)
            val out = LongArray(2)
            val ok = try {
                WkhushDecoderNative.decodeSpan(handle, codes, out)
            } catch (_: LinkageError) {
                false
            } catch (_: RuntimeException) {
                false
            }
            if (!ok) return WkhushDecoderEngine.SpanOutcome(null, false, false)
            val cp = out[0].toInt()
            val label = if (cp in 0xAC00..0xD7A3) cp.toChar().toString() else null
            return WkhushDecoderEngine.SpanOutcome(label, (out[1] and 1L) != 0L, (out[1] and 2L) != 0L)
        }

        override fun close() {
            val h = handle
            handle = 0L
            if (h == 0L) return
            try { WkhushDecoderNative.close(h) } catch (_: LinkageError) {} catch (_: RuntimeException) {}
        }
    }
}
