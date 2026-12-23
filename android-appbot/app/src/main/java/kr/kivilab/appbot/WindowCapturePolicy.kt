package kr.kivilab.appbot

/**
 * Decisions for `a11y_screenshot {windowId, windowOnly:true}` (true per-window capture, Android 14+). No Android types,
 * so the JVM unit tests cover them. It can show pixels another window covers, so every doubt is a refusal: the caller
 * never gets the display crop instead.
 */
internal object WindowCapturePolicy {
    const val MIN_SDK = 34
    const val OWNER_QUIET_MS = 10_000L
    const val MAX_NODES = 4000
    const val MAX_DEPTH = 60

    class Refusal(val code: String, val message: String)

    enum class Mode { DISPLAY, WINDOW, INVALID }

    /** [raw] is the `windowOnly` argument as parsed. Only a real boolean counts: "true" must not fall back to the display crop. */
    fun mode(raw: Any?): Mode = when (raw) {
        null, false -> Mode.DISPLAY
        true -> Mode.WINDOW
        else -> Mode.INVALID
    }

    /** Checks that need no window: the arguments, the Android version, then the owner's opt-in. */
    fun preflight(mode: Mode, hasWindowId: Boolean, sdk: Int, ownerEnabled: Boolean): Refusal? = when {
        mode == Mode.INVALID -> Refusal("invalid_arguments", "windowOnly must be true or false.")
        !hasWindowId -> Refusal("invalid_arguments", "windowOnly needs the windowId of the window to capture (from a11y_windows or a snapshot).")
        sdk < MIN_SDK -> Refusal("unsupported", "windowOnly needs Android 14 (API $MIN_SDK) or newer; this device runs API $sdk.")
        !ownerEnabled -> Refusal("owner_window_capture_disabled",
            "Single-window capture is off. Only the phone owner can turn it on, in the AppBot app under 고급 설정; no tool can.")
        else -> null
    }

    /** What the node walk of the target window found. */
    class Scan(val complete: Boolean, val sensitive: Boolean)

    /** Walks every node, visible or not. An unreadable child or a tree over the budget is "not complete". */
    fun <N> scan(root: N, sensitive: (N) -> Boolean, childCount: (N) -> Int, child: (N, Int) -> N?): Scan {
        var left = MAX_NODES
        var complete = true
        var found = false
        fun go(n: N, depth: Int) {
            if (found) return
            if (left <= 0 || depth > MAX_DEPTH) { complete = false; return }
            left--
            if (sensitive(n)) { found = true; return }
            for (i in 0 until childCount(n)) {
                if (found) return
                if (left <= 0) { complete = false; return }
                val c = child(n, i)
                if (c == null) complete = false else go(c, depth + 1)
            }
        }
        go(root, 0)
        return Scan(complete, found)
    }

    /** May this window be captured? [rootPackage] is null when the window has no readable root of its own. */
    fun window(application: Boolean, rootPackage: String?, ownPackage: String, scan: Scan?): Refusal? = when {
        !application -> Refusal("window_not_capturable", "Only application windows can be captured on their own.")
        rootPackage.isNullOrBlank() || scan == null ->
            Refusal("window_not_capturable", "That window has no readable content, so it cannot be checked for sensitive fields.")
        rootPackage == ownPackage ->
            Refusal("sensitive_window", "AppBot's own windows show access tokens and are not captured on their own.")
        scan.sensitive -> Refusal("sensitive_window", "That window has a password field or data the app marked sensitive.")
        !scan.complete -> Refusal("sensitive_window", "That window could not be checked completely for sensitive fields.")
        else -> null
    }

    /** May the owner's switch turn on? Asked before the phone's lock screen and again after it. */
    fun enable(deviceSecure: Boolean, confirmedByLock: Boolean, quiet: Boolean): Refusal? = when {
        !deviceSecure -> Refusal("no_screen_lock", "화면 잠금(PIN, 패턴, 비밀번호)이 없는 휴대폰에서는 켤 수 없어요.")
        !quiet -> Refusal("tool_active", "MCP 도구가 방금 실행됐어요. 10초 뒤에 직접 다시 켜 주세요.")
        !confirmedByLock -> Refusal("not_confirmed", "휴대폰 잠금 확인이 필요해요.")
        else -> null
    }

    /** After Android returns the image: the same grant (not off, not off and on again) and the same window, app and display? */
    fun after(enabled: Boolean, sameGrant: Boolean, packageBefore: String, displayBefore: Int, packageNow: String, displayNow: Int): Refusal? = when {
        !enabled || !sameGrant -> Refusal("owner_window_capture_disabled", "Single-window capture was turned off during the capture.")
        packageNow != packageBefore || displayNow != displayBefore -> Refusal("target_changed", "The window changed during the capture.")
        else -> null
    }

    /** AccessibilityService.takeScreenshotOfWindow error codes. */
    fun failure(errorCode: Int): Refusal = when (errorCode) {
        2 -> Refusal("no_screenshot_access", "The accessibility service has no screenshot capability: re-enable the AppBot accessibility service after updating the APK.")
        3 -> Refusal("too_frequent", "Android allows one screenshot about every 333 ms: retry shortly.")
        5 -> Refusal("window_not_capturable", "Android cannot capture that window.")
        6 -> Refusal("secure_window", "The window blocks screenshots (secure content).")
        else -> Refusal("screenshot_failed", "Android refused the window screenshot (code $errorCode).")
    }
}

/** Where [OwnerGrant] keeps the switch and its generation. */
internal interface GrantStore {
    val enabled: Boolean
    val generation: Long
    fun write(enabled: Boolean, generation: Long)
}

/**
 * The owner's switch with a generation that moves on every change. A capture or a lock screen that started under an
 * older generation is stale: off-then-on is noticed, and a late lock answer cannot undo a later "off".
 */
internal class OwnerGrant(private val store: GrantStore) {
    val enabled: Boolean get() = store.enabled
    val generation: Long get() = store.generation

    fun disable() = synchronized(LOCK) { store.write(false, store.generation + 1) }

    /** Turns on only for the lock screen asked for under [askedAt], the generation at that moment. */
    fun enable(askedAt: Long?, deviceSecure: Boolean, confirmedByLock: Boolean, quiet: Boolean): WindowCapturePolicy.Refusal? =
        synchronized(LOCK) {
            val refusal = if (askedAt != store.generation)
                WindowCapturePolicy.Refusal("stale_confirmation", "설정이 그 사이에 바뀌었어요. 다시 켜 주세요.")
            else WindowCapturePolicy.enable(deviceSecure, confirmedByLock, quiet)
            if (refusal == null) store.write(true, store.generation + 1)
            refusal
        }

    private companion object { val LOCK = Any() }
}

/** A callback's result and the caller that may have stopped waiting: whatever is not handed over is released. */
internal class LateResult<T : Any>(private val release: (T) -> Unit) {
    private var value: T? = null
    private var closed = false

    @Synchronized fun offer(v: T) { if (closed || value != null) release(v) else value = v }

    /** Hands over what arrived, if anything; anything offered later is released at once. */
    @Synchronized fun take(): T? { closed = true; return value.also { value = null } }

    /**
     * Runs [wait] (false = timed out), then hands over the result. A timeout or an interrupt closes this and releases
     * whatever arrived or arrives later; an interrupt is passed on.
     */
    fun receive(wait: () -> Boolean): Pair<Boolean, T?> {
        var answered = false
        try { answered = wait() } finally { if (!answered) take()?.let(release) }
        return answered to (if (answered) take() else null)
    }
}

/**
 * MCP tool calls in flight. MCP gestures and clicks can reach AppBot's own screen, so the opt-in switch turns on only
 * when no call is running and none ended in the last [WindowCapturePolicy.OWNER_QUIET_MS]. A second check only: the
 * consent boundary is the phone's own screen lock.
 */
internal class ToolActivity(private val clock: () -> Long) {
    private var running = 0
    private var lastEnd: Long? = null

    fun <T> during(block: () -> T): T {
        synchronized(this) { running++ }
        try { return block() } finally { synchronized(this) { running--; lastEnd = clock() } }
    }

    @Synchronized
    fun ownerMayEnable(): Boolean =
        running == 0 && lastEnd.let { it == null || clock() - it >= WindowCapturePolicy.OWNER_QUIET_MS }
}
