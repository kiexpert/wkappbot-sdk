package kr.kivilab.appbot

/** One decision for the inventory, exact tree and package-specific reading routes. */
internal data class WindowRootFacts(
    val windowId: Int?,
    val packageName: String?,
    val visible: Boolean,
    val sensitive: Boolean,
)

/** No package blocklist: every application window Android exposes is listed (owner order 2026-12-12: no refusal the platform does not make itself). */
internal fun applicationPackageAllowed(pkg: String): Boolean = pkg.isNotBlank()

internal fun windowRootReason(
    windowId: Int,
    ime: Boolean,
    root: WindowRootFacts?,
    ownPackage: String,
): String? = when {
    root == null -> "root_missing"
    root.windowId != windowId -> "root_id_mismatch"
    root.packageName.isNullOrBlank() -> "package_missing"
    !root.visible -> "root_not_visible"
    !ime && root.packageName == ownPackage -> "own_application"
    else -> null
}
