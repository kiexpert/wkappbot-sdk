package kr.kivilab.appbot

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Host-owned MCP entry for the opt-in wkadb channel: `wkadb_status` and `wkadb_create` (decision path only, PR-B).
 *
 * Default OFF (two opt-ins, neither writable by a tool):
 *  - the owner switch in SharedPreferences `appbot_wkadb` (`enabled`, default false) is written only by the owner
 *    settings card (WkadbOwnerSwitch);
 *  - the WASM guest host (`wasm_host`, default false) is the second opt-in. While it is off the guest asset is
 *    never read and the existing Kotlin WkadbPolicy decision answers exactly as before. When it is on, the asset is
 *    read once into memory, checked against the pinned sha256 and every host gate call is audited.
 *
 * The Shizuku shell service is not wired in this build: `wkadb_create` returns the policy decision only, and the
 * facts here carry no shell uid (so an enabled policy still refuses as shell_service_disconnected). While the owner
 * switch is on, the only device fact read is whether the Shizuku app is installed (WkadbDeviceProbe -> PackageManager
 * only); nothing is probed while the switch is off or in the Google Play build.
 */
internal object WkadbTools {
    const val STATUS = "wkadb_status"
    const val CREATE = "wkadb_create"
    val NAMES: Set<String> = setOf(STATUS, CREATE)

    const val PREFS = "appbot_wkadb"
    const val KEY_ENABLED = "enabled"
    const val KEY_GENERATION = "generation"
    const val KEY_WASM_HOST = "wasm_host"
    const val WASM_ASSET = "wkadb_policy.wasm"
    const val AUDIT_FILE = "wkadb/audit.jsonl"

    fun schemas(): List<JSONObject> = listOf(
        // readOnlyHint stays false: McpActionGate (unchanged) does not list this tool as read-only, so it is gated
        // like any other tool and the advertised hint must not promise less gating than the phone applies.
        JSONObject().put("name", STATUS)
            .put("description", "Read the wkadb virtual-display channel status. Default OFF: until the phone owner turns wkadb on in the AppBot app, the answer is owner_opt_in_off and nothing changes. Takes no arguments and changes nothing. With the switch on, shizuku.detection says what was checked (package_manager = install state only; running and permission are not wired yet).")
            .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject()).put("additionalProperties", false))
            .put("annotations", JSONObject().put("readOnlyHint", false).put("destructiveHint", false).put("openWorldHint", false)),
        JSONObject().put("name", CREATE)
            .put("description", "wkadb_create decision: asks for a virtual display (width/height 480..2560, dpi 120..640, ttlSec 30..900; defaults 1080x1920@420, 300 s) and returns the policy decision. Default OFF: without the owner's opt-in it answers owner_opt_in_off. The display itself is not created until the Shizuku shell service is wired; the phone's main display (0) is never used.")
            .put("inputSchema", JSONObject().put("type", "object")
                .put("properties", JSONObject()
                    .put("width", JSONObject().put("type", "integer").put("minimum", WkadbPolicy.MIN_DIMENSION).put("maximum", WkadbPolicy.MAX_DIMENSION))
                    .put("height", JSONObject().put("type", "integer").put("minimum", WkadbPolicy.MIN_DIMENSION).put("maximum", WkadbPolicy.MAX_DIMENSION))
                    .put("dpi", JSONObject().put("type", "integer").put("minimum", WkadbPolicy.MIN_DPI).put("maximum", WkadbPolicy.MAX_DPI))
                    .put("ttlSec", JSONObject().put("type", "integer").put("minimum", WkadbPolicy.MIN_TTL_SEC).put("maximum", WkadbPolicy.MAX_TTL_SEC)))
                .put("additionalProperties", false))
            .put("annotations", JSONObject().put("readOnlyHint", false).put("destructiveHint", true).put("openWorldHint", false)),
    )

    fun call(ctx: Context, name: String, args: JSONObject): JSONObject? {
        if (name !in NAMES) return null
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val generation = prefs.getLong(KEY_GENERATION, 0L)
        val enabled = prefs.getBoolean(KEY_ENABLED, false)
        // Default OFF, and the Google Play build: nothing is probed and no PackageManager call is made.
        val signals = if (enabled && !BuildConfig.PLAY) WkadbDeviceProbe.signals(ctx) else WkadbShizukuProbe.Signals()
        val facts = WkadbGuestHost.Facts(
            enabled = enabled,
            generation = generation,
            expectedGeneration = generation,
            sdkInt = Build.VERSION.SDK_INT,
            shizuku = WkadbShizukuProbe.facts(signals),
            shizukuDetection = signals.detection,
            playBuild = BuildConfig.PLAY,
        )
        val guest = guestHost(ctx, prefs)
        return if (name == STATUS) WkadbGuestHost.decideStatus(facts, guest.host, guest.error, args)
        else WkadbGuestHost.decideCreate(facts, guest.host, guest.error, args)
    }

    private class Guest(val host: WkadbGuestHost?, val error: String?)

    private fun guestHost(ctx: Context, prefs: SharedPreferences): Guest {
        if (!prefs.getBoolean(KEY_WASM_HOST, false)) return Guest(null, null) // default OFF: the asset is never read
        val bytes = runCatching { ctx.assets.open(WASM_ASSET).use { it.readBytes() } }.getOrNull()
            ?: return Guest(null, WkadbGuestHost.GUEST_ASSET_MISSING)
        val audit = CapabilityAudit(onLine = { line -> appendAudit(ctx, line) })
        val loaded = WkadbGuestHost.loadFrom({ bytes }, audit = audit) // single read: the same ByteArray is checked and kept
        return Guest(loaded.host, loaded.error)
    }

    private fun appendAudit(ctx: Context, line: String) {
        runCatching {
            val file = File(ctx.filesDir, AUDIT_FILE)
            file.parentFile?.mkdirs()
            FileOutputStream(file, true).use { it.write((line + "\n").toByteArray(Charsets.UTF_8)) }
        }
    }
}
