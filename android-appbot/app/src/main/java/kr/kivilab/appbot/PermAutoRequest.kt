package kr.kivilab.appbot

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-dialog bookkeeping for the automatic runtime-permission request a media tool triggers when
 * it answers `needsPermission` (media_list, media_read, media_pcm_probe). The dialog itself is
 * the existing perm_request path ([DevicePerms.launchRequest] -> PermRequestActivity), never a
 * second implementation. While one request screen is in progress no further dialog is started,
 * so back-to-back tool calls cannot stack system popups. No android.* types here, so the rule
 * runs in the plain JVM unit test.
 */
object PermAutoRequest {
    private val inFlight = AtomicBoolean(false)

    /** True while a system permission request screen is in progress. */
    fun inFlight(): Boolean = inFlight.get()

    /** Marks a request screen as in progress; false when one is already in progress. */
    fun begin(): Boolean = inFlight.compareAndSet(false, true)

    /** The request screen closed (granted, denied or dismissed). */
    fun finished() { inFlight.set(false) }

    /**
     * Keeps the tool's `needsPermission` refusal JSON and adds `launched`: calls [launch] (the
     * existing perm_request launcher) for the first missing permission, only when no request
     * screen is already in progress. One dialog at a time: the rest of the names stay in
     * `needsPermission` and are asked on the next call after this screen closes.
     */
    fun attach(result: JSONObject, names: List<String>, launch: (String) -> Boolean): JSONObject {
        val name = names.firstOrNull()
        val launched = name != null && !inFlight() && try { launch(name) } catch (_: Exception) { false }
        return result.put("launched", launched)
    }
}
