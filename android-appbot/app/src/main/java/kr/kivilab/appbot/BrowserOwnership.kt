package kr.kivilab.appbot

/** One page's input owner. Mutations run on the UI thread. */
internal class BrowserOwnership {
    @Volatile var ownerReason: String? = null
        private set
    var epoch: Long = 0
        private set

    fun takeOver(reason: String): Boolean {
        if (ownerReason != null) return false
        ++epoch
        ownerReason = reason
        return true
    }

    fun resumeAgent(): Boolean {
        if (ownerReason == null) return false
        ++epoch
        ownerReason = null
        return true
    }

    fun accepts(startedAt: Long): Boolean = ownerReason == null && epoch == startedAt
}
