package kr.kivilab.appbot

/** One page's input owner. Mutations run on the UI thread. */
internal class BrowserOwnership {
    @Volatile var ownerReason: String? = null
        private set
    var epoch: Long = 0
        private set

    private var explicitHandoff = false

    fun takeOver(reason: String, explicit: Boolean = false): Boolean {
        if (ownerReason != null) return false
        ++epoch
        explicitHandoff = explicit
        ownerReason = reason
        return true
    }

    fun resumeAgent(): Boolean {
        if (ownerReason == null) return false
        ++epoch
        explicitHandoff = false
        ownerReason = null
        return true
    }

    fun releaseTouchOnAppSwitch(): Boolean = !explicitHandoff && resumeAgent()

    fun accepts(startedAt: Long): Boolean = ownerReason == null && epoch == startedAt
}
