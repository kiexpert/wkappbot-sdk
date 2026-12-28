package kr.kivilab.appbot

/**
 * Decides the next step of the agy Google sign-in from ONE page observation.
 * Pure Kotlin, no Android import. Output is exactly one of Press, ChooseAccount, OwnerNeeded,
 * TakeCode, Wait. The account name, the one-time code and any token are never part of an output
 * object, so nothing returned here can carry them into a log or a state text.
 *
 * Measured page order on the phone (2026-12-27):
 *   1. account chooser (host accounts.google.com)
 *   2. /signin/oauth/v3/firstparty/nativeapp with the cancel and sign-in buttons (labels in the code are Hangul)
 *   3. https://antigravity.google/oauth-callback, which shows the one-time code
 */
class AgyRoadSteps(
    private val ownerAccount: String?,
    private val signedInAccounts: List<String>,
) {
    /** One observed page: host and path of its address, and the visible button labels. */
    data class Page(val host: String, val path: String, val labels: List<String>)

    sealed class Step {
        data class Press(val label: String) : Step() { override fun toString() = "PRESS" }
        object ChooseAccount : Step() { override fun toString() = "CHOOSE_ACCOUNT" }
        data class OwnerNeeded(val reason: String) : Step() { override fun toString() = "OWNER_NEEDED" }
        object TakeCode : Step() { override fun toString() = "TAKE_CODE" }
        object Wait : Step() { override fun toString() = "WAIT" }
    }

    fun decide(page: Page?): Step {
        if (page == null) return Step.Wait
        val host = page.host.lowercase()
        return when {
            host == GOOGLE_HOST && page.path == CHOOSER_PATH -> chooseAccount()
            host == GOOGLE_HOST && page.path == NATIVE_PATH -> nativeSignIn(page.labels)
            host == CODE_HOST && page.path == CALLBACK_PATH -> Step.TakeCode
            else -> Step.OwnerNeeded("unknown page")
        }
    }

    private fun chooseAccount(): Step {
        val named = ownerAccount?.takeIf { it.isNotBlank() }
        if (named != null) {
            return if (signedInAccounts.any { it.equals(named, ignoreCase = true) }) Step.ChooseAccount
            else Step.OwnerNeeded("named account is not signed in")
        }
        return if (signedInAccounts.size == 1) Step.ChooseAccount
        else Step.OwnerNeeded("several accounts and no account named")
    }

    private fun nativeSignIn(labels: List<String>): Step {
        // any label outside the measured pair, or any password/check text, is a page the owner must see
        val extra = labels.firstOrNull { it !in MEASURED_LABELS && it !in PRESS_LABELS }
        if (extra != null) return Step.OwnerNeeded("unexpected button on sign-in page")
        val press = PRESS_LABELS.firstOrNull { it in labels }
            ?: return Step.OwnerNeeded("no sign-in button on sign-in page")
        return Step.Press(press)
    }

    companion object {
        const val GOOGLE_HOST = "accounts.google.com"
        const val CHOOSER_PATH = "/AccountChooser"        // ASSUMED path: the brief measured the page by name only
        const val NATIVE_PATH = "/signin/oauth/v3/firstparty/nativeapp"
        const val CODE_HOST = "antigravity.google"
        const val CALLBACK_PATH = "/oauth-callback"

        /** Press candidates, in order. Only these exact labels are ever pressed. */
        val PRESS_LABELS = listOf("로그인", "Sign in", "계속", "Continue")
        private val MEASURED_LABELS = setOf("로그인", "취소")

        /**
         * Plan question. Single plan: answer 0. Several: prefer the one not named Starter, and only
         * when exactly one such plan exists; otherwise null (owner needed). Returns index and name.
         */
        fun planChoice(names: List<String>, maxNumber: Int): Pair<Int, String>? {
            if (maxNumber == 1) return 1 to (names.firstOrNull()?.trim() ?: "")
            if (names.size != maxNumber) return null
            val notStarter = names.withIndex().filter { !it.value.trim().equals("Starter", ignoreCase = true) }
            return if (notStarter.size == 1) (notStarter[0].index + 1) to notStarter[0].value.trim() else null
        }

        /** A numbered plan line, assumed form "1) Name" or "1. Name" (format not measured; the brief gave the prompt only). */
        val PLAN_LINE = Regex("""^\s*(\d+)[.)]\s+(.+?)\s*$""")

        /** Parses "Enter plan number (1-N, or q to cancel):" and returns N, or null when the prompt is not that. */
        fun planMaxFromPrompt(line: String): Int? =
            Regex("""Enter plan number \(1-(\d+), or q to cancel\):""").find(line)?.groupValues?.get(1)?.toIntOrNull()
    }
}
