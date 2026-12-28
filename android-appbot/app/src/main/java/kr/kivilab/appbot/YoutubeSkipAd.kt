package kr.kivilab.appbot

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject

/**
 * First automation (kih skill android-appbot-a11y-mcp-app-howto step 7): while a YouTube window is
 * interactive and this is switched on, press its "Skip ad" button through the accessibility
 * tree the moment it appears. AppBotA11yService calls [maybeSkip] from onAccessibilityEvent;
 * everything else here is just the persisted toggle, press counter, and the debug-only fixture
 * override CI uses to prove the one-second press latency without a real YouTube install.
 */
object YoutubeSkipAd {

    const val YOUTUBE_PACKAGE = "com.google.android.youtube"

    private const val KEY_ENABLED = "skip_ad_enabled"
    private const val KEY_PRESS_COUNT = "skip_ad_press_count"
    private const val KEY_DEBUG_FIXTURE_MODE = "debug_skip_ad_fixture_mode"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        if (isEnabled(ctx) != enabled) clearStages()
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
        AppBotA11yService.instance?.updateYoutubeRotationRecovery()
    }

    fun pressCount(ctx: Context): Int = prefs(ctx).getInt(KEY_PRESS_COUNT, 0)

    // Latest bounded status only. Never include node text, window ids, URLs or package names.
    private data class Stage(val name: String, val atMs: Long)
    @Volatile private var lastEventStage: Stage? = null
    @Volatile private var lastSecondaryStage: Stage? = null

    private fun clearStages() {
        lastEventStage = null
        lastSecondaryStage = null
    }

    internal fun noteStage(secondary: Boolean, stage: String) {
        val entry = Stage(stage, SystemClock.elapsedRealtime())
        if (secondary) lastSecondaryStage = entry else lastEventStage = entry
    }

    internal fun diagnosticStatus(ctx: Context): JSONObject {
        fun encode(stage: Stage?): Any = stage?.let { JSONObject().put("stage", it.name)
            .put("ageMs", (SystemClock.elapsedRealtime() - it.atMs).coerceAtLeast(0L)) } ?: JSONObject.NULL
        return JSONObject().put("accessibilityBound", AppBotA11yService.instance != null)
            .put("pressCount", pressCount(ctx))
            .put("lastEvent", encode(lastEventStage))
            .put("lastSecondaryScan", encode(lastSecondaryStage))
    }

    // In-memory only (not persisted): CI's own latency proof reads these straight off /health
    // instead of polling `adb shell uiautomator dump` + `adb pull` in a loop -- real run
    // 46264077702 measured 16015ms with the dump/pull loop under a slow/loaded runner, even
    // though the actual press landed almost immediately; that loop was timing its own external
    // I/O round-trip, not AppBotA11yService's reaction speed. These two in-app timestamps are the
    // authoritative source instead, same reasoning as reading /health for the Eye overlay's own
    // proof rather than a UI dump that can't see a second WindowManager window.
    data class FixtureProof(val displayId: Int, val shownAtEpochMs: Long, val clickedAtEpochMs: Long? = null)

    @Volatile
    var fixtureProof: FixtureProof? = null
        private set
    val fixtureShownAtEpochMs: Long? get() = fixtureProof?.shownAtEpochMs

    @Volatile
    var fixtureRoute: String? = null
        private set

    @Volatile
    var lastPressedAtEpochMs: Long? = null
        private set

    /** Debug builds only: DebugSkipAdFixtureActivity calls this the moment its button is shown. */
    fun markFixtureShown(ctx: Context, displayId: Int) {
        if (!debugFixtureMode(ctx)) return
        fixtureRoute = "awaiting_event"
        fixtureProof = FixtureProof(displayId, System.currentTimeMillis())
    }

    fun markFixtureClicked(ctx: Context, displayId: Int) {
        if (!debugFixtureMode(ctx)) return
        val proof = fixtureProof ?: return
        if (proof.displayId == displayId && proof.clickedAtEpochMs == null) {
            fixtureProof = proof.copy(clickedAtEpochMs = System.currentTimeMillis())
        }
    }

    internal fun noteFixtureRoute(ctx: Context, pkg: String, stage: String) {
        if (pkg == ctx.packageName && debugFixtureMode(ctx) && fixtureProof?.clickedAtEpochMs == null) {
            fixtureRoute = stage
        }
    }

    internal fun recordPress(ctx: Context) {
        prefs(ctx).edit().putInt(KEY_PRESS_COUNT, pressCount(ctx) + 1).apply()
        lastPressedAtEpochMs = System.currentTimeMillis()
    }

    /**
     * Debug builds only: when set, [targetPackageMatches] also accepts this debug app's own package and the debug kakao fixture package (never any other). Lets CI prove the press mechanic against a small fixture Activity inside
     * this very (debug) app, since the real YouTube app isn't installed on the CI emulator image.
     * DeviceChecks.isDebugBuild gates this off entirely in a release build, same pattern as
     * UpdateManager's own debug base-url override.
     */
    fun setDebugFixtureMode(ctx: Context, enabled: Boolean) {
        if (!DeviceChecks.isDebugBuild(ctx)) return
        prefs(ctx).edit().putBoolean(KEY_DEBUG_FIXTURE_MODE, enabled).apply()
    }

    private fun debugFixtureMode(ctx: Context): Boolean =
        DeviceChecks.isDebugBuild(ctx) && prefs(ctx).getBoolean(KEY_DEBUG_FIXTURE_MODE, false)

    fun targetPackageMatches(ctx: Context, packageName: String?): Boolean =
        packageName == YOUTUBE_PACKAGE ||
            // Debug fixture mode: this debug app and the debug kakao fixture APK (background Skip Ad QA) only, not any package.
            (debugFixtureMode(ctx) && (packageName == ctx.packageName || packageName == KakaoTools.PKG))

    /** Scans the event's exact window for a clickable "skip ad" node and clicks it. */
    internal fun maybeSkip(ctx: Context, service: AppBotA11yService, packageName: String, windowId: Int): YoutubeSkipRescan.Result {
        if (!isEnabled(ctx)) return YoutubeSkipRescan.Result.SwitchOff
        val stage = service.clickSkipAdForEvent(packageName, windowId)
        if (stage != "action_dispatched") return YoutubeSkipRescan.Result.NoPress(stage)
        recordPress(ctx)
        return YoutubeSkipRescan.Result.Pressed
    }

    private val SKIP_WORDS = listOf("skip ad", "skip ads", "skip", "건너뛰기", "광고 건너뛰기")

    /**
     * True for YouTube's skip control: text/desc starting with Skip (or its Korean label), or a skip button view id
     * (*skip_ad_button, *skip_ads_button, *skip_button, *skip_ad_button_text, *modern_skip_ad_text).
     * A label with a digit is the countdown ("Skip in 5" or its Korean form), not the button. Pure, so
     * fixture-testable.
     */
    fun isSkipLabel(text: CharSequence?, desc: CharSequence?, viewId: String?): Boolean {
        // Specific ids only: a broad "skip_ad" match also hits AppBot's own settings_skip_ad_switch and turns the feature off.
        val labels = listOf(text, desc)
        if (labels.any { c -> c?.any { it.isDigit() } == true }) return false
        if (isSkipViewId(viewId)) return true
        return labels.any { c ->
            val t = c?.toString()?.trim()?.lowercase().orEmpty()
            t.isNotEmpty() && t.length <= 40 &&
                SKIP_WORDS.any { t.startsWith(it) } && !t.startsWith("skip navigation")
        }
    }

    private val SKIP_IDS = listOf(
        "skip_ad_button", "skip_ads_button", "skip_button", "skip_ad_button_text", "modern_skip_ad_text"
    )

    /** True for the skip button's own view ids (any package prefix). */
    fun isSkipViewId(viewId: String?): Boolean {
        val id = viewId?.lowercase().orEmpty()
        return SKIP_IDS.any { id.endsWith(it) }
    }

    /** Fully qualified YouTube ids for the framework's own id lookup. */
    val youtubeSkipViewIds: List<String> = SKIP_IDS.map { "$YOUTUBE_PACKAGE:id/$it" }

    /** Words for the framework's own text lookup (case-insensitive contains); isSkipLabel filters the result. */
    val skipSearchWords: List<String> = listOf("skip", "건너뛰기")
}
