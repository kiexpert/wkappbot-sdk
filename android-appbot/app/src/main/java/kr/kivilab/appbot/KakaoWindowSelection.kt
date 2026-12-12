package kr.kivilab.appbot

internal data class KakaoWindowKey(val displayId: Int, val windowId: Int)
internal data class KakaoWindow<T>(val key: KakaoWindowKey, val root: T)

/** Exact requests never consult focus. An unpinned request may use foreground or one unique window. */
internal fun <T> selectKakaoWindow(
    candidates: List<KakaoWindow<T>>,
    exact: KakaoWindowKey?,
    activeWindowId: () -> Int?,
): KakaoWindow<T>? {
    if (exact != null) return candidates.singleOrNull { it.key == exact }
    val active = activeWindowId()
    if (active != null) return candidates.singleOrNull { it.key.windowId == active }
    return candidates.singleOrNull()
}

internal fun <T> KakaoWindow<T>.resolveAgain(
    lookup: (KakaoWindowKey) -> KakaoWindow<T>?,
): KakaoWindow<T>? = lookup(key)?.takeIf { it.key == key && it.root == root }
