package kr.kivilab.appbot

/** Which `git` verbs sit behind the owner write opt-in (release build and paired OAuth connection). */
internal object OwnerGitGate {
    private val optIn = setOf("login", "status", "branch-create", "file-write", "file-edit", "commit", "push")

    fun needsOptIn(argv: List<String>): Boolean = argv.firstOrNull() == "git" && argv.getOrNull(1) in optIn
}
