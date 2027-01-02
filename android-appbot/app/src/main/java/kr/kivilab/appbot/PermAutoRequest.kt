package kr.kivilab.appbot

import org.json.JSONObject

/**
 * One-dialog bookkeeping for the automatic runtime-permission request a media tool triggers when
 * it answers `needsPermission` (media_list, media_read, media_pcm_probe). The dialog itself is
 * the existing perm_request path ([DevicePerms.launchRequest] -> PermRequestActivity), never a
 * second implementation. While one request screen is in progress no further dialog is started,
 * so back-to-back tool calls cannot stack system popups. No android.* types here, so the rule
 * runs in the plain JVM unit test.
 *
 * Single owner: only [DevicePerms.launchRequest] calls [begin]/[finished]; [attach] only reads
 * [inFlight] before it calls the launcher. A screen the user never closes (an Android background
 * activity-launch drop or a lost finish callback) stops blocking new requests after
 * [IN_FLIGHT_TTL_MS], so the guard cannot stick on for the rest of the process.
 */
object PermAutoRequest {
    const val IN_FLIGHT_TTL_MS = 120_000L

    private var active = false
    private var startedAt = 0L

    /** True while a system permission request screen is in progress (not stale past the TTL). */
    @Synchronized
    fun inFlight(now: Long = System.currentTimeMillis()): Boolean {
        if (!active) return false
        if (now - startedAt < IN_FLIGHT_TTL_MS) return true
        active = false
        return false
    }

    /** Marks a request screen as in progress; false when one is already in progress. */
    @Synchronized
    fun begin(now: Long = System.currentTimeMillis()): Boolean {
        if (inFlight(now)) return false
        active = true
        startedAt = now
        return true
    }

    /** The request screen closed (granted, denied or dismissed). */
    @Synchronized
    fun finished() { active = false }

    /**
     * Keeps the tool's `needsPermission` refusal JSON and adds `launched`: calls [launch] (the
     * existing perm_request launcher) for the first missing permission, only when no request
     * screen is already in progress. One dialog at a time: the rest of the names stay in
     * `needsPermission` and are asked on the next call after this screen closes.
     */
    @Synchronized
    fun attach(result: JSONObject, names: List<String>, now: Long = System.currentTimeMillis(),
               launch: (String) -> Boolean): JSONObject {
        val name = names.firstOrNull()
        val launched = name != null && !inFlight(now) && try { launch(name) } catch (_: Exception) { false }
        return result.put("launched", launched)
    }
}
