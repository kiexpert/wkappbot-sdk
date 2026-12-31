package kr.kivilab.appbot.ui
/** Exact current production code validation only, host test extraction. */
internal object Rank15LocalCandidateWriter {
        internal fun validCode(value: Int): Boolean {
            if (value !in 0..32767) return false
            var seen = 0
            for (shift in 0..12 step 3) {
                val mask = 1 shl ((value shr shift) and 7)
                if (seen and mask != 0) return false
                seen = seen or mask
            }
            return true
        }
}
