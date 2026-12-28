package kr.kivilab.appbot.ui

import java.io.File

/**
 * Two builds of the same bridge ship: a baseline arm64 one and an armv8.2 dot-product + fp16 one (faster decode).
 * Exactly one is loaded. The faster one needs every core to report the features; anything doubtful gets the
 * baseline, because a wrong guess is an illegal instruction that kills the process.
 */
internal object DictationNativeLibrary {
    private const val BASELINE = "wk_dictation_whisper"
    private const val DOTPROD = "wk_dictation_whisper_dotprod"

    fun supportsDotprod(cpuInfo: String): Boolean {
        val cores = cpuInfo.lineSequence().filter { it.startsWith("Features") }
            .map { it.substringAfter(':').trim().split(Regex("\\s+")).toSet() }.toList()
        return cores.isNotEmpty() && cores.all { it.containsAll(listOf("asimddp", "asimdhp", "fphp")) }
    }

    enum class Variant { NOT_LOADED, BASELINE, DOTPROD }
    @Volatile var loadedVariant = Variant.NOT_LOADED
        private set

    private val loaded: Boolean by lazy {
        val fast = try { supportsDotprod(File("/proc/cpuinfo").readText()) } catch (_: Exception) { false }
        if (fast) {
            try {
                System.loadLibrary(DOTPROD)
                loadedVariant = Variant.DOTPROD
                return@lazy true
            } catch (_: LinkageError) { /* not packaged or refused: baseline */ }
        }
        System.loadLibrary(BASELINE)
        loadedVariant = Variant.BASELINE
        true
    }

    /** Throws LinkageError when no engine is packaged, as System.loadLibrary did. */
    fun load() { check(loaded) }
}
