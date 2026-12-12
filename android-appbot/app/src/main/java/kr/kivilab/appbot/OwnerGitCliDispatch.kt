package kr.kivilab.appbot

/** Implements the existing harness decision; no extra permission or retry. */
internal object OwnerGitCliDispatch {
    fun <T> afterHarness(refusal: String?, onRefused: () -> T, execute: () -> T): T =
        if (refusal == null) execute() else onRefused()
}
