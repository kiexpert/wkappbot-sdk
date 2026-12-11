package kr.kivilab.appbot

/** One decision for the inventory, exact tree and package-specific reading routes. */
internal data class WindowRootFacts(
    val windowId: Int?,
    val packageName: String?,
    val visible: Boolean,
    val sensitive: Boolean,
)

internal fun applicationPackageAllowed(pkg: String): Boolean =
    pkg != "android" && !pkg.startsWith("com.android.") &&
        !pkg.endsWith(".packageinstaller") && !pkg.endsWith(".permissioncontroller")

internal fun windowRootReason(
    windowId: Int,
    ime: Boolean,
    root: WindowRootFacts?,
    ownPackage: String,
): String? = when {
    root == null -> "root_missing"
    root.windowId != windowId -> "root_id_mismatch"
    root.packageName.isNullOrBlank() -> "package_missing"
    !ime && !applicationPackageAllowed(root.packageName) -> "system_application"
    !root.visible -> "root_not_visible"
    root.sensitive -> "root_sensitive"
    !ime && root.packageName == ownPackage -> "own_application"
    else -> null
}
