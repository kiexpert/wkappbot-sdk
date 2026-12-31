package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * Decisions for the opt-in `wkadb` virtual-display channel (Shizuku shell uid 2000).
 *
 * Pure Kotlin/JVM — no Android imports — so the local JVM unit tests and the jvmhost shared-source build cover it
 * without the Android SDK. Safety invariants kept here:
 *  - default OFF; only the owner settings card can turn the switch on (no MCP tool, intent or other broadcast),
 *  - no main-display fallback: a launch only ever targets an active wkadb display, never display 0,
 *  - display flags never request ALWAYS_UNLOCKED or SECURE (the lock screen and FLAG_SECURE are respected),
 *  - loopback only for the wireless ADB provider, financial apps detected and refused/refused as targets.
 */
internal object WkadbPolicy {
    const val FEATURE = "wkadb"
    const val OPT_IN_PATH = "AppBot 홈 > 고급 설정 > 개발툴 > wkadb"
    const val DETECTION = "heuristic_package_list"
    const val MIN_SDK = 33
    const val SHELL_UID = 2000
    const val MAX_DISPLAYS = 1

    const val MIN_DIMENSION = 480
    const val MAX_DIMENSION = 2560
    const val DEFAULT_WIDTH = 1080
    const val DEFAULT_HEIGHT = 1920
    const val MIN_DPI = 120
    const val MAX_DPI = 640
    const val DEFAULT_DPI = 420
    const val MIN_TTL_SEC = 30
    const val DEFAULT_TTL_SEC = 300
    const val MAX_TTL_SEC = 900

    const val PROVIDER_SHIZUKU = "shizuku"
    const val PROVIDER_WIRELESS_ADB = "adb"

    const val FINANCIAL_WARNING = "financial_app_foreground"
    const val FINANCE_ADVICE = "금융 앱을 쓰기 전에 wkadb 스위치를 한 번 눌러 끄세요."
    const val RECOVERY_SHIZUKU = "Wi-Fi 연결 → Shizuku 앱 열기 → Start (무선 디버깅). 다시 페어링할 필요 없음."
    const val RECOVERY_WIRELESS_ADB = "개발자 옵션 → 무선 디버깅을 켜 주세요. 페어링은 유지되어 새 포트를 자동으로 찾아 다시 연결해요."

    // DisplayManager.VIRTUAL_DISPLAY_FLAG_* bits (public API values; kept here so this file stays Android-free).
    val FLAG_PUBLIC = 1 shl 0
    val FLAG_PRESENTATION = 1 shl 1
    val FLAG_SECURE = 1 shl 2
    val FLAG_OWN_CONTENT_ONLY = 1 shl 3
    val FLAG_AUTO_MIRROR = 1 shl 4
    val FLAG_SUPPORTS_TOUCH = 1 shl 6
    val FLAG_ROTATES_WITH_CONTENT = 1 shl 7
    val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
    val FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS = 1 shl 9
    val FLAG_TRUSTED = 1 shl 10
    val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
    val FLAG_ALWAYS_UNLOCKED = 1 shl 12
    val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
    val FLAG_OWN_FOCUS = 1 shl 14

    /** Never requested: unlocking bypass, secure capture, mirroring, launcher decorations. */
    val FORBIDDEN_FLAGS = FLAG_PRESENTATION or FLAG_SECURE or FLAG_AUTO_MIRROR or FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS or FLAG_ALWAYS_UNLOCKED

    private val BASE_FLAGS = FLAG_PUBLIC or FLAG_SUPPORTS_TOUCH or FLAG_OWN_CONTENT_ONLY or FLAG_ROTATES_WITH_CONTENT or
        FLAG_DESTROY_CONTENT_ON_REMOVAL or FLAG_TRUSTED or FLAG_OWN_DISPLAY_GROUP or FLAG_TOUCH_FEEDBACK_DISABLED

    // ---- state model -----------------------------------------------------------------------------------------------

    enum class State(val wire: String) {
        DISABLED("disabled"),
        SHIZUKU_MISSING("shizuku_missing"),
        SHIZUKU_STOPPED("shizuku_stopped"),
        PERMISSION_REQUIRED("permission_required"),
        REBOOT_EXPIRED("reboot_expired"),
        READY("ready"),
    }

    data class ShizukuFacts(
        val installed: Boolean = false,
        val running: Boolean = false,
        val permissionGranted: Boolean = false,
    )

    fun state(enabled: Boolean, shizuku: ShizukuFacts, rebootExpired: Boolean = false): State = when {
        !enabled -> State.DISABLED
        rebootExpired -> State.REBOOT_EXPIRED
        !shizuku.installed -> State.SHIZUKU_MISSING
        !shizuku.running -> State.SHIZUKU_STOPPED
        !shizuku.permissionGranted -> State.PERMISSION_REQUIRED
        else -> State.READY
    }

    data class Refusal(val code: String, val message: String)

    fun ownerOff(): Refusal = Refusal("owner_opt_in_off",
        "wkadb is off. Only the phone owner can turn it on, in the AppBot app under 고급 설정 > 개발툴 > wkadb; no tool can.")

    private fun invalidSize() = Refusal("invalid_size", "width and height must be $MIN_DIMENSION..$MAX_DIMENSION pixels.")
    private fun invalidDpi() = Refusal("invalid_dpi", "dpi must be $MIN_DPI..$MAX_DPI.")
    private fun invalidTtl() = Refusal("invalid_ttl", "ttlSec must be $MIN_TTL_SEC..$MAX_TTL_SEC seconds.")

    // ---- virtual display flags -------------------------------------------------------------------------------------

    /** Display flags for the chosen Android API level, or null below [MIN_SDK] (no TRUSTED shell display there). */
    fun displayFlags(sdkInt: Int): Int? = when {
        sdkInt < MIN_SDK -> null
        sdkInt >= 34 -> BASE_FLAGS or FLAG_OWN_FOCUS
        else -> BASE_FLAGS
    }

    fun flagNames(sdkInt: Int): List<String> = when {
        sdkInt < MIN_SDK -> emptyList()
        sdkInt >= 34 -> listOf("PUBLIC", "SUPPORTS_TOUCH", "OWN_CONTENT_ONLY", "ROTATES_WITH_CONTENT",
            "DESTROY_CONTENT_ON_REMOVAL", "TRUSTED", "OWN_DISPLAY_GROUP", "TOUCH_FEEDBACK_DISABLED", "OWN_FOCUS")
        else -> listOf("PUBLIC", "SUPPORTS_TOUCH", "OWN_CONTENT_ONLY", "ROTATES_WITH_CONTENT",
            "DESTROY_CONTENT_ON_REMOVAL", "TRUSTED", "OWN_DISPLAY_GROUP", "TOUCH_FEEDBACK_DISABLED")
    }

    // ---- wkadb_create arguments and preflight ----------------------------------------------------------------------

    data class CreateRequest(val width: Int, val height: Int, val dpi: Int, val ttlSec: Int)

    private val CREATE_KEYS = setOf("width", "height", "dpi", "ttlSec")

    /**
     * Parses `wkadb_create` arguments. Omitted fields take the defaults (1080x1920@420, 300 s); unknown keys, wrong
     * types and out-of-range values are refused instead of silently clamped.
     */
    fun createRequest(raw: Map<String, Any?> = emptyMap()): Pair<CreateRequest?, Refusal?> {
        val extra = raw.keys.firstOrNull { it !in CREATE_KEYS }
        if (extra != null) return null to Refusal("invalid_arguments",
            "wkadb_create takes only width, height, dpi and ttlSec (unexpected: $extra).")
        val width = intValue(raw["width"], DEFAULT_WIDTH) ?: return null to invalidSize()
        val height = intValue(raw["height"], DEFAULT_HEIGHT) ?: return null to invalidSize()
        val dpi = intValue(raw["dpi"], DEFAULT_DPI) ?: return null to invalidDpi()
        val ttl = intValue(raw["ttlSec"], DEFAULT_TTL_SEC) ?: return null to invalidTtl()
        if (width !in MIN_DIMENSION..MAX_DIMENSION || height !in MIN_DIMENSION..MAX_DIMENSION) return null to invalidSize()
        if (dpi !in MIN_DPI..MAX_DPI) return null to invalidDpi()
        if (ttl !in MIN_TTL_SEC..MAX_TTL_SEC) return null to invalidTtl()
        return CreateRequest(width, height, dpi, ttl) to null
    }

    private fun intValue(v: Any?, default: Int): Int? = when (v) {
        null -> default
        is Int -> v
        is Short -> v.toInt()
        is Long -> if (v in Int.MIN_VALUE..Int.MAX_VALUE) v.toInt() else null
        is Double -> if (v.isFinite() && v == v.toLong().toDouble() && v >= Int.MIN_VALUE && v <= Int.MAX_VALUE) v.toInt() else null
        is Float -> if (v.isFinite() && v % 1f == 0f && v >= Int.MIN_VALUE && v <= Int.MAX_VALUE) v.toInt() else null
        else -> null
    }

    /** Everything `wkadb_create` checks before touching the shell service, in order. */
    fun createRefusal(
        enabled: Boolean,
        sdkInt: Int,
        shizuku: ShizukuFacts,
        rebootExpired: Boolean = false,
        shellUid: Int? = null,
        trustedDisplayGranted: Boolean = false,
        screenLocked: Boolean = false,
        financialForeground: Boolean = false,
        activeDisplays: Int = 0,
        playBuild: Boolean = false,
    ): Refusal? {
        if (!enabled) return ownerOff()
        if (playBuild) return Refusal("unsupported", "wkadb is not available in the Google Play build.")
        if (sdkInt < MIN_SDK) return Refusal("unsupported_sdk",
            "wkadb needs Android 13 (API $MIN_SDK) or newer; this device runs API $sdkInt.")
        if (financialForeground) return Refusal("financial_app_foreground",
            "금융 앱을 쓰는 중에는 켜지 않아요. 앱을 닫거나 스위치를 끈 뒤 다시 시도해 주세요.")
        if (screenLocked) return Refusal("screen_locked",
            "The screen is locked. wkadb does not bypass the lock screen.")
        when (state(true, shizuku, rebootExpired)) {
            State.SHIZUKU_MISSING -> return Refusal("shizuku_not_installed",
                "Shizuku is not installed. Install Shizuku and start it once, then try again.")
            State.SHIZUKU_STOPPED -> return Refusal("shizuku_not_running",
                "Shizuku is not running. Open the Shizuku app and press Start.")
            State.PERMISSION_REQUIRED -> return Refusal("shizuku_permission_required",
                "Shizuku permission has not been granted to AppBot yet. Allow it from the wkadb card, then try again.")
            State.REBOOT_EXPIRED -> return Refusal("reboot_expired",
                "wkadb stopped when the phone restarted. $RECOVERY_SHIZUKU")
            State.DISABLED -> return ownerOff()
            State.READY -> Unit
        }
        if (activeDisplays >= MAX_DISPLAYS) return Refusal("display_limit_reached",
            "wkadb allows only one virtual display at a time. Close the active one first.")
        if (shellUid == null) return Refusal("shell_service_disconnected", "The Shizuku shell service is not connected.")
        if (shellUid != SHELL_UID) return Refusal("shell_uid_required",
            "wkadb needs the shell user (uid $SHELL_UID); uid $shellUid is refused (root backends are not allowed).")
        if (!trustedDisplayGranted) return Refusal("trusted_display_permission_denied",
            "Android did not grant com.android.shell ADD_TRUSTED_DISPLAY on this device/OS build.")
        return null
    }

    // ---- owner switch and generation -------------------------------------------------------------------------------

    enum class SwitchActor { OWNER, MCP_TOOL, INTENT, NOTIFICATION }

    fun mayEnable(actor: SwitchActor): Boolean = actor == SwitchActor.OWNER

    fun mayDisable(actor: SwitchActor): Boolean = actor == SwitchActor.OWNER || actor == SwitchActor.NOTIFICATION

    // ---- network: loopback only ------------------------------------------------------------------------------------

    /** The wireless ADB provider connects to the loopback interface only; any other host is refused. */
    fun isLoopbackAllowed(host: String?): Boolean {
        if (host == null) return false
        return host == "127.0.0.1" || host == "::1" || host.equals("localhost", ignoreCase = true)
    }

    fun loopbackEndpoint(port: Int): String? = if (port in 1..65535) "127.0.0.1:$port" else null

    // ---- financial app heuristic (on-device only, never sent anywhere) -----------------------------------------------

    private val FINANCE_PACKAGES = listOf(
        "com.kiwoom", "com.kakaobank", "com.kbstar", "com.shinhan", "com.wooribank", "com.hanabank",
        "com.truefriend", "viva.republica.toss", "com.tossbank",
        "com.kbcard", "com.shinhancard", "com.hyundaicard", "com.samsungcard", "com.lottecard", "com.bccard",
        "com.nh.smartbanking", "com.nh.allonebank", "com.ibk", "com.kbankapp", "com.epost.psf.smartbanking",
        "com.miraeasset", "com.nhqv",
    )

    private val FINANCE_WORDS = listOf("은행", "뱅크", "증권", "카드", "금융", "bank", "securities", "card", "finance")

    fun isFinancePackage(packageName: String?): Boolean {
        val pkg = packageName?.lowercase() ?: return false
        if (pkg.isEmpty()) return false
        return FINANCE_PACKAGES.any { pkg == it || pkg.startsWith("$it.") }
    }

    /** Heuristic: known finance package prefixes or an installed label/package carrying a finance keyword. */
    fun looksFinancial(packageName: String?, label: String? = null): Boolean {
        if (isFinancePackage(packageName)) return true
        val hay = ((packageName ?: "") + " " + (label ?: "")).lowercase()
        return FINANCE_WORDS.any { hay.contains(it) }
    }

    data class SensitiveStatus(
        val foregroundOnPhone: String? = null,
        val financialWarning: String? = null,
        val advice: String? = null,
        val lastSecureRefusal: String? = null,
        val virtualDisplayHasFinance: Boolean = false,
    )

    fun sensitiveStatus(
        foregroundOnPhone: String?,
        foregroundLabel: String? = null,
        virtualPackages: List<String> = emptyList(),
        lastSecureRefusal: String? = null,
    ): SensitiveStatus {
        val finance = looksFinancial(foregroundOnPhone, foregroundLabel)
        return SensitiveStatus(
            foregroundOnPhone = foregroundOnPhone,
            financialWarning = if (finance) FINANCIAL_WARNING else null,
            advice = if (finance) FINANCE_ADVICE else null,
            lastSecureRefusal = lastSecureRefusal,
            virtualDisplayHasFinance = virtualPackages.any { looksFinancial(it) },
        )
    }

    // ---- wkadb_launch: active wkadb display only, never the main display -------------------------------------------

    private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    fun launchRefusal(
        enabled: Boolean,
        displayId: Int,
        activeDisplayIds: Set<Int>,
        packageName: String?,
        screenLocked: Boolean = false,
        playBuild: Boolean = false,
    ): Refusal? {
        if (!enabled) return ownerOff()
        if (playBuild) return Refusal("unsupported", "wkadb is not available in the Google Play build.")
        if (displayId <= 0 || displayId !in activeDisplayIds) return Refusal("unknown_display",
            "displayId must be an active wkadb virtual display; the phone's main display (0) and other displays are never used, and there is no fallback.")
        if (packageName.isNullOrBlank() || !PACKAGE_NAME.matches(packageName)) return Refusal("invalid_package",
            "packageName must be an exact Android package name.")
        if (screenLocked) return Refusal("screen_locked", "The screen is locked. wkadb does not bypass the lock screen.")
        if (looksFinancial(packageName)) return Refusal("sensitive_app_refused",
            "금융 앱은 wkadb로 자동화하지 않아요. 공식 API나 직접 조작을 이용해 주세요.")
        return null
    }

    /** The only display a launch may go to: an active wkadb display. Null means refuse — never a fallback to 0. */
    fun resolveLaunchDisplay(requested: Int, activeDisplayIds: Set<Int>): Int? =
        requested.takeIf { it > 0 && it in activeDisplayIds }

    /** True when the phone's own focused window changed during a launch. */
    fun phoneFocusStolen(beforePackage: String?, afterPackage: String?): Boolean = beforePackage != afterPackage

    fun launchAfterFocus(beforePhonePackage: String?, afterPhonePackage: String?, enabled: Boolean, sameGrant: Boolean): Refusal? = when {
        !enabled || !sameGrant -> ownerOff()
        beforePhonePackage != afterPhonePackage -> Refusal("phone_focus_stolen",
            "The phone's own focused window changed from ${beforePhonePackage ?: "none"} to ${afterPhonePackage ?: "none"}; the virtual display was closed.")
        else -> null
    }

    // ---- reboot expiry and recovery guidance -----------------------------------------------------------------------

    data class RebootStatus(val expired: Boolean = false, val reason: String? = null, val recovery: String? = null)

    fun bootChanged(savedBootCount: Int?, currentBootCount: Int?, savedEnabledAtElapsed: Long?, nowElapsed: Long): Boolean = when {
        savedBootCount != null && currentBootCount != null -> savedBootCount != currentBootCount
        savedEnabledAtElapsed != null -> nowElapsed < savedEnabledAtElapsed
        else -> false
    }

    fun rebootStatus(
        wasEnabledBeforeReboot: Boolean,
        bootChanged: Boolean,
        provider: String = PROVIDER_SHIZUKU,
        providerRunning: Boolean,
    ): RebootStatus {
        val expired = wasEnabledBeforeReboot && (bootChanged || !providerRunning)
        if (!expired) return RebootStatus()
        return if (provider == PROVIDER_WIRELESS_ADB) {
            RebootStatus(true, if (bootChanged) "port_changed" else "wireless_debugging_off", RECOVERY_WIRELESS_ADB)
        } else {
            RebootStatus(true, "shizuku_not_running", RECOVERY_SHIZUKU)
        }
    }

    // ---- wkadb_status JSON -----------------------------------------------------------------------------------------

    data class ShellStatus(val uid: Int? = null, val trustedDisplayPermission: String = "unknown")

    data class ShizukuStatus(
        val installed: Boolean = false,
        val running: Boolean = false,
        val version: Int? = null,
        val backend: String? = null,
        val permission: String = "unknown",
        /** What was actually observed to fill this status (e.g. "package_manager" = install state only). */
        val detection: String = "none",
    )

    data class WirelessAdbStatus(
        val available: Boolean = false,
        val paired: Boolean = false,
        val connected: Boolean = false,
        val endpoint: String? = null,
        val loopback: Boolean = true,
    )

    data class DisplayStatus(
        val displayId: Int,
        val width: Int,
        val height: Int,
        val dpi: Int,
        val state: String = "on",
        val remainingMs: Long,
        val flags: List<String>,
    )

    data class FocusChange(val atMs: Long, val before: String?, val after: String?)

    data class FocusStatus(
        val phoneFocusedPackage: String? = null,
        val focusChanged: Boolean = false,
        val lastChange: FocusChange? = null,
    )

    private fun nullable(v: Any?): Any = v ?: JSONObject.NULL

    /** Serialized `wkadb_status` payload; when the owner switch is off it reports owner_opt_in_off and stops there. */
    fun statusJson(
        enabled: Boolean,
        sdkInt: Int,
        shizuku: ShizukuStatus = ShizukuStatus(),
        shell: ShellStatus = ShellStatus(),
        wirelessAdb: WirelessAdbStatus = WirelessAdbStatus(),
        reboot: RebootStatus = RebootStatus(),
        displays: List<DisplayStatus> = emptyList(),
        focus: FocusStatus = FocusStatus(),
        sensitive: SensitiveStatus = SensitiveStatus(),
        provider: String = PROVIDER_SHIZUKU,
        lastCloseReason: String? = null,
    ): String = statusObject(enabled, sdkInt, shizuku, shell, wirelessAdb, reboot, displays, focus, sensitive, provider, lastCloseReason).toString()

    fun statusObject(
        enabled: Boolean,
        sdkInt: Int,
        shizuku: ShizukuStatus = ShizukuStatus(),
        shell: ShellStatus = ShellStatus(),
        wirelessAdb: WirelessAdbStatus = WirelessAdbStatus(),
        reboot: RebootStatus = RebootStatus(),
        displays: List<DisplayStatus> = emptyList(),
        focus: FocusStatus = FocusStatus(),
        sensitive: SensitiveStatus = SensitiveStatus(),
        provider: String = PROVIDER_SHIZUKU,
        lastCloseReason: String? = null,
    ): JSONObject {
        val facts = ShizukuFacts(shizuku.installed, shizuku.running, shizuku.permission == "granted")
        val current = state(enabled, facts, reboot.expired)
        val obj = JSONObject()
        obj.put("ok", true)
        obj.put("feature", FEATURE)
        obj.put("enabled", enabled)
        obj.put("state", current.wire)
        obj.put("ownerSwitch", JSONObject().put("where", OPT_IN_PATH).put("writableByTools", false))
        if (!enabled) {
            obj.put("reason", "owner_opt_in_off")
            obj.put("optInPath", OPT_IN_PATH)
            return obj
        }
        obj.put("provider", provider)
        obj.put("sdkInt", sdkInt)
        obj.put("shell", JSONObject()
            .put("uid", nullable(shell.uid))
            .put("trustedDisplayPermission", shell.trustedDisplayPermission))
        obj.put("shizuku", JSONObject()
            .put("installed", shizuku.installed)
            .put("running", shizuku.running)
            .put("version", nullable(shizuku.version))
            .put("backend", nullable(shizuku.backend))
            .put("permission", shizuku.permission)
            .put("detection", shizuku.detection))
        obj.put("wirelessAdb", JSONObject()
            .put("available", wirelessAdb.available)
            .put("paired", wirelessAdb.paired)
            .put("connected", wirelessAdb.connected)
            .put("endpoint", nullable(wirelessAdb.endpoint))
            .put("loopback", wirelessAdb.loopback))
        obj.put("reboot", JSONObject()
            .put("expired", reboot.expired)
            .put("reason", nullable(reboot.reason))
            .put("recovery", nullable(reboot.recovery)))
        val list = JSONArray()
        for (d in displays) {
            list.put(JSONObject()
                .put("displayId", d.displayId)
                .put("width", d.width)
                .put("height", d.height)
                .put("dpi", d.dpi)
                .put("state", d.state)
                .put("remainingMs", d.remainingMs)
                .put("flags", JSONArray(d.flags)))
        }
        obj.put("displays", list)
        obj.put("focus", JSONObject()
            .put("phoneFocusedPackage", nullable(focus.phoneFocusedPackage))
            .put("focusChanged", focus.focusChanged)
            .put("lastChange", focus.lastChange?.let { c ->
                JSONObject().put("atMs", c.atMs).put("before", nullable(c.before)).put("after", nullable(c.after))
            } ?: JSONObject.NULL))
        obj.put("sensitive", JSONObject()
            .put("foregroundOnPhone", nullable(sensitive.foregroundOnPhone))
            .put("financialWarning", nullable(sensitive.financialWarning))
            .put("advice", nullable(sensitive.advice))
            .put("lastSecureRefusal", nullable(sensitive.lastSecureRefusal))
            .put("virtualDisplayHasFinance", sensitive.virtualDisplayHasFinance)
            .put("detection", DETECTION))
        obj.put("limits", JSONObject()
            .put("maxDisplays", MAX_DISPLAYS)
            .put("defaultTtlSec", DEFAULT_TTL_SEC)
            .put("maxTtlSec", MAX_TTL_SEC)
            .put("width", "$MIN_DIMENSION..$MAX_DIMENSION")
            .put("height", "$MIN_DIMENSION..$MAX_DIMENSION")
            .put("dpi", "$MIN_DPI..$MAX_DPI"))
        obj.put("lastCloseReason", nullable(lastCloseReason))
        return obj
    }
}

/** Where [WkadbOwnerSwitch] keeps the owner's opt-in switch and its generation. */
internal interface WkadbSwitchStore {
    val enabled: Boolean
    val generation: Long
    fun write(enabled: Boolean, generation: Long)
}

/**
 * The owner's wkadb opt-in switch (default OFF) with a generation that moves on every change. Only the owner
 * settings card can turn it on; tools, intents and other broadcasts are refused, so no MCP tool can enable wkadb.
 * A call that started under an older generation (off-then-on) is stale via [stillValid].
 */
internal class WkadbOwnerSwitch(private val store: WkadbSwitchStore) {
    val enabled: Boolean get() = store.enabled
    val generation: Long get() = store.generation

    fun enable(actor: WkadbPolicy.SwitchActor, state: WkadbPolicy.State): WkadbPolicy.Refusal? = synchronized(LOCK) {
        if (!WkadbPolicy.mayEnable(actor)) return@synchronized WkadbPolicy.Refusal("owner_only",
            "wkadb can only be turned on by the phone owner in the AppBot app under 고급 설정 > 개발툴 > wkadb; no tool, intent or broadcast can.")
        val refusal = readinessRefusal(state)
        if (refusal == null) store.write(true, store.generation + 1)
        refusal
    }

    fun disable(actor: WkadbPolicy.SwitchActor): WkadbPolicy.Refusal? = synchronized(LOCK) {
        if (!WkadbPolicy.mayDisable(actor)) return@synchronized WkadbPolicy.Refusal("owner_only",
            "wkadb can only be turned off by the phone owner (settings card or its notification action).")
        store.write(false, store.generation + 1)
        null
    }

    /** A call that started under [startedAt] may still act only while the same grant is on. */
    fun stillValid(startedAt: Long): Boolean = synchronized(LOCK) { store.enabled && store.generation == startedAt }

    private fun readinessRefusal(state: WkadbPolicy.State): WkadbPolicy.Refusal? = when (state) {
        WkadbPolicy.State.READY -> null
        WkadbPolicy.State.DISABLED -> WkadbPolicy.ownerOff()
        WkadbPolicy.State.SHIZUKU_MISSING -> WkadbPolicy.Refusal("shizuku_not_installed",
            "Shizuku 앱이 설치되어 있지 않아요. Shizuku를 설치하고 한 번 시작한 뒤 다시 시도해 주세요.")
        WkadbPolicy.State.SHIZUKU_STOPPED -> WkadbPolicy.Refusal("shizuku_not_running",
            "Shizuku가 실행 중이 아니에요. Shizuku 앱을 열고 Start를 눌러 주세요.")
        WkadbPolicy.State.PERMISSION_REQUIRED -> WkadbPolicy.Refusal("shizuku_permission_required",
            "Shizuku 권한이 아직 허용되지 않았어요. wkadb 카드나 Shizuku 앱에서 허용해 주세요.")
        WkadbPolicy.State.REBOOT_EXPIRED -> WkadbPolicy.Refusal("reboot_expired",
            "재부팅 후 wkadb가 꺼졌어요. ${WkadbPolicy.RECOVERY_SHIZUKU}")
    }

    private companion object { val LOCK = Any() }
}
