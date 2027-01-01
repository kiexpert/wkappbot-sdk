package kr.kivilab.appbot

import org.json.JSONObject

/**
 * Owner-switch policy for the opt-in 24-hour pairing skills-lock receipt (the `skills_lock_pairing` setting).
 *
 * Same rule as the wkadb owner switch ([WkadbPolicy]): only the phone owner in the AppBot app settings screen can
 * turn it ON — no MCP tool, intent or other broadcast — so an AI under the skills-lock can never loosen its own
 * lock through `app_settings_set`. Tools may read the switch (`app_settings_get`) and turn it OFF; turning it off
 * forgets every pairing receipt at once.
 */
internal object SkillsLockPairingPolicy {
    const val SETTING = "skills_lock_pairing"
    const val OPT_IN_PATH = "AppBot 홈 > 고급 설정 > 개발툴 > 스킬 잠금 페어링 24시간"
    const val OWNER_ONLY = "owner_only"

    /** Only the owner's app screen may turn the switch on. */
    fun mayEnable(actor: WkadbPolicy.SwitchActor): Boolean = actor == WkadbPolicy.SwitchActor.OWNER

    /** The owner and a tool may turn it off: a tool can make the lock stricter, never looser. */
    fun mayDisable(actor: WkadbPolicy.SwitchActor): Boolean = actor == WkadbPolicy.SwitchActor.OWNER ||
        actor == WkadbPolicy.SwitchActor.MCP_TOOL || actor == WkadbPolicy.SwitchActor.NOTIFICATION

    /** Null when the change is allowed for [actor], otherwise the fixed error code. */
    fun refusal(actor: WkadbPolicy.SwitchActor, enabled: Boolean): String? = when {
        enabled && !mayEnable(actor) -> OWNER_ONLY
        !enabled && !mayDisable(actor) -> OWNER_ONLY
        else -> null
    }

    /** The wkadb-style owner-switch descriptor for app_settings_get and the refusal result. */
    fun ownerSwitchJson(): JSONObject = JSONObject().put("where", OPT_IN_PATH).put("writableByTools", false)
}

/** Where [SkillsLockPairingOwnerSwitch] keeps the owner's opt-in switch (SharedPreferences on Android). */
internal interface SkillsLockPairingStore {
    var enabled: Boolean
}

/**
 * The owner's `skills_lock_pairing` opt-in switch (default OFF). Only the owner settings screen can turn it on;
 * an MCP tool is refused with `owner_only` for an enable and may only turn it off.
 */
internal class SkillsLockPairingOwnerSwitch(private val store: SkillsLockPairingStore) {
    val enabled: Boolean get() = store.enabled

    /** Null when accepted and written, otherwise the refusal code; a refused call leaves the switch unchanged. */
    fun set(actor: WkadbPolicy.SwitchActor, enabled: Boolean): String? = synchronized(LOCK) {
        SkillsLockPairingPolicy.refusal(actor, enabled)?.let { return@synchronized it }
        store.enabled = enabled
        null
    }

    private companion object { val LOCK = Any() }
}
