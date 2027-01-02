package kr.kivilab.appbot.ui

import java.io.File

/**
 * Startup owner of the pure-token wkhush syllable decoder host (`wkhush-decoder-abi/1`).
 *
 * Boot order on the dictation worker thread, before any frame is read:
 *  1. if `incoming/package.wkdec` + `incoming/release.json` are present, verify the host release
 *     pin and install the package atomically (a refused incoming package stays on disk and its
 *     fixed code is reported; it never stops dictation);
 *  2. load and re-verify the active package through the private core engine, falling back to a
 *     verified `last_good` when the active copy is corrupt;
 *  3. publish the honest diagnostic [WkhushDecoderStatus] for `dictation_status`
 *     (`decoder_status`, MCP JSON only).
 *
 * With no package (or no native decoder) the host returns no utterance decoder and the shipped
 * `wkhush_only` path is byte-for-byte the previous behaviour: no text, no final, no crash, no
 * external ASR fallback.
 */
internal class WkhushDecoderHost private constructor(
    private val loaded: WkhushDecoderStore.Loaded?,
) : AutoCloseable {
    @Volatile private var closed = false

    /** A new utterance decoder bound to the loaded engine; null when no package is active. */
    fun createUtteranceDecoder(): WkhushUtteranceDecoder? {
        val l = loaded ?: return null
        if (closed) return null
        return WkhushUtteranceDecoder(l.engine, WkhushUtteranceDecoder.NativeExtractor())
    }

    override fun close() {
        if (closed) return
        closed = true
        loaded?.let { runCatching { it.close() } }
    }

    companion object {
        /**
         * Serializes installs and boots in this process: the import tool and a capture start both
         * write the same install root (`incoming/`, `packages/`, `state.json`), and the import
         * writes its two incoming files as a pair. Reentrant (Java monitor).
         */
        private val lock = Any()

        /** Runs [block] while holding the decoder install-root lock (reentrant). */
        internal fun <T> locked(block: () -> T): T = synchronized(lock) { block() }

        /** The app-private install root under `noBackupFilesDir` (`wkhush-decoder`). */
        fun root(noBackupFilesDir: File): File = File(noBackupFilesDir, WkhushDecoderContract.ROOT_DIR_NAME)

        fun boot(root: File): WkhushDecoderHost = boot(root, NativeWkhushDecoderFactory)

        fun boot(root: File, factory: WkhushDecoderEngine.Factory): WkhushDecoderHost = locked {
            val store = WkhushDecoderStore(root, factory)
            var error: String? = null
            var loaded: WkhushDecoderStore.Loaded? = null
            try {
                store.bootIncoming()
            } catch (e: WkhushDecoderContract.Refusal) {
                error = e.code
            } catch (_: RuntimeException) {
                error = "incoming_failed"
            } catch (_: LinkageError) {
                error = "incoming_failed"
            } catch (_: OutOfMemoryError) {
                // A package copy that cannot fit leaves dictation on the shipped path.
                error = "incoming_failed"
            }
            try {
                loaded = store.loadActive()
            } catch (e: WkhushDecoderContract.Refusal) {
                if (error == null) error = e.code
            } catch (_: RuntimeException) {
                if (error == null) error = "load_failed"
            } catch (_: OutOfMemoryError) {
                if (error == null) error = "load_failed"
            }
            publish(loaded, error)
            WkhushDecoderHost(loaded)
        }

        /**
         * Republishes [WkhushDecoderStatus] from the install root without touching `incoming/`:
         * the active package on disk is loaded and verified when one exists, and [error] becomes
         * `last_error`. Used by the import tool after a refused source copy so an on-disk active
         * package is not hidden (also after an app restart, where the in-memory status starts at
         * `not_started`). A fresh root reports `error` with the fixed code.
         */
        fun publishDiskState(root: File, factory: WkhushDecoderEngine.Factory = NativeWkhushDecoderFactory, error: String?) {
            locked {
                var loaded: WkhushDecoderStore.Loaded? = null
                try {
                    loaded = WkhushDecoderStore(root, factory).loadActive()
                } catch (_: WkhushDecoderContract.Refusal) {
                } catch (_: RuntimeException) {
                } catch (_: OutOfMemoryError) {
                }
                publish(loaded, error)
                loaded?.let { l -> runCatching { l.close() } }
            }
        }

        private fun publish(loaded: WkhushDecoderStore.Loaded?, error: String?) {
            if (loaded == null) {
                val noPackage = error == null || error == "not_installed" || error == "no_usable_package"
                WkhushDecoderStatus.publish(WkhushDecoderStatus.Snapshot(
                    state = if (noPackage) "no_package" else "error",
                    lastError = if (error == "not_installed") null else error,
                ))
                return
            }
            WkhushDecoderStatus.publish(WkhushDecoderStatus.Snapshot(
                state = "active",
                packageVersion = loaded.version,
                fallback = loaded.fallback,
                fallbackReason = loaded.fallbackReason,
                labels = loaded.manifest.labels,
                refs = loaded.manifest.refs,
                lastError = error,
            ))
        }
    }
}
