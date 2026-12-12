package kr.kivilab.appbot

/** Numeric dotted comparison shared with the signed download update path. */
internal fun isNewerCoreVersion(a: String, b: String): Boolean {
    val x = a.split('.').map { it.toIntOrNull() ?: 0 }
    val y = b.split('.').map { it.toIntOrNull() ?: 0 }
    for (i in 0 until maxOf(x.size, y.size)) {
        val p = x.getOrElse(i) { 0 }
        val q = y.getOrElse(i) { 0 }
        if (p != q) return p > q
    }
    return false
}

/** Called with already verified candidates; keep installed precedence on equal versions. */
internal fun <T : Any, R : Any> firstUsableCore(
    installed: T?,
    bundled: T?,
    version: (T) -> String,
    load: (T) -> R?
): R? {
    val bundleFirst = installed != null && bundled != null &&
        isNewerCoreVersion(version(bundled), version(installed))
    val candidates = if (bundleFirst) listOfNotNull(bundled, installed) else listOfNotNull(installed, bundled)
    for (candidate in candidates) load(candidate)?.let { return it }
    return null
}
