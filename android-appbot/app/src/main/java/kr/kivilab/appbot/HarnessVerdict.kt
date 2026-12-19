package kr.kivilab.appbot

/** One guard decision. verdict is allow | warn | block; source is "core" (the signed JS core decided), "fallback" (the compiled stub decided). */
data class HarnessVerdict(val verdict: String, val text: String = "", val skill: String? = null, val source: String = "fallback", val coreVersion: String? = null) {
    val blocks: Boolean get() = verdict == "block"
}
