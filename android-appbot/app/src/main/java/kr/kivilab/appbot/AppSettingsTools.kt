package kr.kivilab.appbot

import android.content.Context
import android.content.Intent
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

/** App-owned preferences only. Never opens Android settings or exports credentials. */
internal object AppSettingsTools {
    const val GET = "app_settings_get"
    const val SET = "app_settings_set"
    val names = setOf(GET, SET)

    fun schemas(): List<JSONObject> = listOf(
        schema(GET, "Read AppBot video ad automation, status overlay, mini browser lens, browser desktop mode, browser slot notifications, the pairing skills-lock switch and the AI bell nudge switch (each ownerSwitch says tools cannot turn it on).", false),
        schema(SET, "Enable or disable AppBot video ad automation, the status overlay, the mini browser lens (on by default, opt-out), the in-app browser's desktop mode (browser_desktop: on by default, a desktop Chrome User-Agent + wide viewport; off gives the WebView's Android User-Agent), browser slot notifications (on by default, opt-out), turn off the 24-hour pairing skills-lock receipt or turn off the AI bell nudge, without opening the app. The pairing receipt and the AI bell nudge can only be read or turned off through tools: turning either on is owner-only in the AppBot app settings screen (ownerSwitch.writableByTools=false). The overlays require existing Android permission; poll app_settings_get for its actual state.", true)
    )

    private fun schema(name: String, description: String, write: Boolean): JSONObject {
        val props = JSONObject()
        if (write) props.put("setting", JSONObject().put("type", "string")
            .put("enum", JSONArray(listOf("video_ad_skip", "eye_overlay", "browser_lens", "browser_desktop", "browser_slots", "skills_lock_pairing", AiBellNudge.SETTING))))
            .put("enabled", JSONObject().put("type", "boolean"))
        val schema = JSONObject().put("type", "object").put("properties", props)
            .put("additionalProperties", false)
        if (write) schema.put("required", JSONArray(listOf("setting", "enabled")))
        return JSONObject().put("name", name).put("description", description).put("inputSchema", schema)
            .put("annotations", JSONObject().put("readOnlyHint", !write)
                .put("destructiveHint", write).put("openWorldHint", false)
                .put("idempotentHint", true))
    }

    private fun status(ctx: Context): JSONObject = JSONObject()
        .put("videoAdSkip", YoutubeSkipAd.isEnabled(ctx))
        .put("videoAdDiagnostic", YoutubeSkipAd.diagnosticStatus(ctx))
        .put("eyeOverlayShowing", EyeOverlayService.isShowing)
        .put("eyeOverlayPermissionGranted", Settings.canDrawOverlays(ctx))
        .put("browserLensEnabled", BrowserLens.isEnabled(ctx))
        .put("browserDesktopMode", BrowserController.isDesktopDefault(ctx))
        .put("browserSlotNotificationsEnabled", BrowserSlotNotifications.isEnabled(ctx))
        .put("skillsLockPairingEnabled", SkillsLockPairingSetting.isEnabled(ctx))
        .put("skillsLockPairingOwnerSwitch", SkillsLockPairingPolicy.ownerSwitchJson())
        .put("aiBellNudgeEnabled", AiBellNudge.isEnabled(ctx))
        .put("aiBellNudgeOwnerSwitch", AiBellNudgeSwitchPolicy.ownerSwitchJson())

    private fun error(ctx: Context, code: String) = status(ctx).put("error", code)

    fun call(ctx: Context, name: String, args: JSONObject): JSONObject {
        if (name == GET) return if (args.length() == 0) status(ctx) else error(ctx, "invalid_arguments")
        val setting = args.opt("setting") as? String ?: return error(ctx, "invalid_arguments")
        val enabled = args.opt("enabled") as? Boolean ?: return error(ctx, "invalid_arguments")
        if (args.length() != 2) return error(ctx, "invalid_arguments")
        when (setting) {
            "video_ad_skip" -> YoutubeSkipAd.setEnabled(ctx, enabled)
            "browser_lens" -> {
                if (enabled && !Settings.canDrawOverlays(ctx)) return error(ctx, "android_overlay_permission_required")
                BrowserLens.setEnabled(ctx, enabled)
            }
            "browser_desktop" -> BrowserController.setDesktopDefault(ctx, enabled)
            "browser_slots" -> BrowserSlotNotifications.setEnabled(ctx, enabled)
            AiBellNudge.SETTING -> {
                val refusal = AiBellNudge.setEnabled(ctx, enabled, WkadbPolicy.SwitchActor.MCP_TOOL)
                if (refusal != null) return error(ctx, refusal).put("setting", setting)
                    .put("requestedEnabled", enabled).put("ownerSwitch", AiBellNudgeSwitchPolicy.ownerSwitchJson())
            }
            "eye_overlay" -> {
                if (enabled && !Settings.canDrawOverlays(ctx)) return error(ctx, "android_overlay_permission_required")
                val target = Intent(ctx, EyeOverlayService::class.java)
                try {
                    if (enabled) {
                        if (ctx.startService(target) == null) return error(ctx, "overlay_service_unavailable")
                    } else ctx.stopService(target)
                } catch (_: SecurityException) {
                    return error(ctx, "android_overlay_permission_required")
                } catch (_: IllegalStateException) {
                    return error(ctx, "android_service_start_blocked")
                }
            }
            SkillsLockPairingPolicy.SETTING -> {
                val refusal = SkillsLockPairingSetting.setEnabled(ctx, enabled, WkadbPolicy.SwitchActor.MCP_TOOL)
                if (refusal != null) return error(ctx, refusal).put("setting", setting)
                    .put("requestedEnabled", enabled).put("ownerSwitch", SkillsLockPairingPolicy.ownerSwitchJson())
            }
            else -> return error(ctx, "invalid_arguments")
        }
        return status(ctx).put("accepted", true).put("setting", setting).put("requestedEnabled", enabled)
    }
}

/**
 * Owner switch for the opt-in pairing skills-lock receipt (off by default): when on, a required-skill read counts for the same pairingId and list version
 * for 24 hours across its MCP sessions. It never covers another pairing, and turning it off or revoking/rotating the pairing forgets every pairing read.
 * The switch itself follows [SkillsLockPairingPolicy]: only the owner in the app settings screen turns it on; a tool can only turn it off.
 */
internal object SkillsLockPairingSetting {
    private const val PREFS = "appbot_settings"
    private const val KEY_ENABLED = SkillsLockPairingPolicy.SETTING

    private fun store(ctx: Context): SkillsLockPairingStore = object : SkillsLockPairingStore {
        private val prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        override var enabled: Boolean
            get() = prefs.getBoolean(KEY_ENABLED, false)
            set(value) { prefs.edit().putBoolean(KEY_ENABLED, value).apply() }
    }

    fun isEnabled(ctx: Context): Boolean = runCatching { store(ctx).enabled }.getOrDefault(false)

    /**
     * Changes the switch for [actor]. Returns null when applied, or the refusal code (owner_only) when only the
     * owner in the app settings screen may make this change; a refused call leaves the stored switch unchanged.
     */
    fun setEnabled(ctx: Context, enabled: Boolean, actor: WkadbPolicy.SwitchActor): String? {
        val refusal = runCatching { SkillsLockPairingOwnerSwitch(store(ctx)).set(actor, enabled) }
            .getOrElse { return "unavailable" }
        if (refusal != null) return refusal
        apply(ctx)
        return null
    }

    /** Loads the persisted switch into the gate (called when the app's registry binds). */
    fun apply(ctx: Context) {
        ClientSessions.gate.setSkillsLockPairingTtl(if (isEnabled(ctx)) McpActionGate.PAIRING_TTL_MS else 0L)
    }
}
