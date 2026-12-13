package kr.kivilab.appbot

/** One page's input owner. Mutations run on the UI thread. */
internal class BrowserOwnership {
    @Volatile var ownerReason: String? = null
        private set
    var epoch: Long = 0
        private set

    private var explicitHandoff = false
    private var controlReturn: (() -> Unit)? = null

    fun bindControlReturn(callback: (() -> Unit)?) {
        // Keep the recipient pinned while the owner is still holding the tab.
        if (ownerReason == null) controlReturn = callback
    }

    fun takeOver(reason: String, explicit: Boolean = false): Boolean {
        if (ownerReason != null) return false
        ++epoch
        explicitHandoff = explicit
        ownerReason = reason
        return true
    }

    fun resumeAgent(notify: Boolean = true): Boolean {
        if (ownerReason == null) return false
        ++epoch
        explicitHandoff = false
        ownerReason = null
        if (notify) runCatching { controlReturn?.invoke() }
        return true
    }

    fun releaseTouchOnAppSwitch(): Boolean = !explicitHandoff && resumeAgent()

    fun accepts(startedAt: Long): Boolean = ownerReason == null && epoch == startedAt

    companion object {
        /** Clear ordinary ownership across the app without skipping later tabs or explicit handoffs. */
        fun releaseTouchesOnAppSwitch(owners: Iterable<BrowserOwnership>): Boolean {
            var changed = false
            for (owner in owners) if (owner.releaseTouchOnAppSwitch()) changed = true
            return changed
        }
    }
}
