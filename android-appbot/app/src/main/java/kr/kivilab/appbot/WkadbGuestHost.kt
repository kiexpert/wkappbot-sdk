package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Host side of the wkadb WASM guest (wk_host/0, phase 1) — the thin Kotlin/JVM adapter mirroring
 * experiments/wkadb-wasm/host_adapter.mjs and the v0.2 guest spec (2026-12-29).
 *
 * Pure Kotlin/JVM (no Android imports): the pin check, the host gates and the audit are unit-tested on the JVM.
 * The guest is never trusted with an invariant; the host enforces each one itself:
 *  - the guest asset is read once into memory, its sha256 is compared with [PIN_SHA256], and the same bytes are
 *    kept for the WASM compiler (no second file read, so no TOCTOU window between check and compile),
 *  - default OFF: every capability starts with the owner switch and the generation check,
 *  - Shizuku shell only as uid 2000 (a root backend is refused),
 *  - display flags are recomputed by the host ([hostCanonicalFlags]): TRUSTED required, FORBIDDEN never, exact mask,
 *  - a displayId must be > 0 and in the host's active map (never display 0), explicit component only,
 *  - loopback only the literal 127.0.0.1 and the host's own discovered port,
 *  - every capability call goes through [dispatch], which writes pre and post lines to one append-only JSONL
 *    audit ([CapabilityAudit]): monotonic seq, fixed fields only, guest strings JSON-escaped.
 */
internal class WkadbGuestHost private constructor(
    private val guestBytes: ByteArray,
    val sha256: String,
    private val clock: () -> Long,
    val session: String,
    val audit: CapabilityAudit,
) {
    /** The exact bytes whose sha256 matched the pin; compile these, never re-read the asset. */
    internal fun verifiedBytes(): ByteArray = guestBytes

    val size: Int get() = guestBytes.size

    /** Consent is recorded per (id, sha256): new bytes are a new key and need the owner's consent again. */
    val consentKey: String get() = "$MODULE:$sha256"

    /** What the host reports about the loaded guest (no bytes, no secrets). */
    fun describe(): JSONObject = JSONObject()
        .put("module", MODULE).put("sha256", sha256).put("pinVerified", true).put("size", size).put("session", session)

    // ---- plans and facts -----------------------------------------------------------------------------------------

    /** Host-owned facts re-checked on every call (never taken from the guest). */
    data class Host(
        val enabled: Boolean = false,
        val generation: Long = 0L,
        val expectedGeneration: Long? = null,
        val uid: Int? = null,
        val sdkInt: Int = 0,
        val activeDisplays: Set<Int> = emptySet(),
    )

    data class CreatePlan(val width: Int, val height: Int, val dpi: Int, val flags: Int, val ttlSec: Int)

    data class LaunchPlan(val displayId: Int, val packageName: String, val component: String, val explicitComponentOnly: Boolean)

    data class InputPlan(val displayId: Int, val gesture: String, val args: List<Int>)

    /** Result of a host gate: `ok` with the host-built command (argv/endpoint) or a fixed `host_*` error. */
    data class Gate(
        val ok: Boolean,
        val error: String? = null,
        val op: String? = null,
        val argv: List<String> = emptyList(),
        val displayId: Int = 0,
        val width: Int = 0,
        val height: Int = 0,
        val dpi: Int = 0,
        val flags: Int = 0,
        val ttlSec: Int = 0,
        val endpoint: String? = null,
    )

    /** Outcome of [load]: the verified host, or a refusal with the digest that was actually computed. */
    class Loaded internal constructor(val host: WkadbGuestHost?, val error: String?, val sha256: String) {
        val ok: Boolean get() = host != null
    }

    /** Facts snapshot for the status/create decision path. Defaults are the default OFF state. */
    data class Facts(
        val enabled: Boolean = false,
        val generation: Long = 0L,
        val expectedGeneration: Long? = null,
        val sdkInt: Int = 0,
        val shizuku: WkadbPolicy.ShizukuFacts = WkadbPolicy.ShizukuFacts(),
        val shizukuDetection: String = WkadbPolicy.ShizukuStatus().detection,
        val rebootExpired: Boolean = false,
        val shellUid: Int? = null,
        val trustedDisplayGranted: Boolean = false,
        val screenLocked: Boolean = false,
        val financialForeground: Boolean = false,
        val activeDisplays: Set<Int> = emptySet(),
        val playBuild: Boolean = false,
        val provider: String = WkadbPolicy.PROVIDER_SHIZUKU,
        val lastCloseReason: String? = null,
    ) {
        fun host(): Host = Host(enabled = enabled, generation = generation,
            expectedGeneration = expectedGeneration ?: generation, uid = shellUid, sdkInt = sdkInt,
            activeDisplays = activeDisplays)
    }

    // ---- single dispatch (pre + post audit) ----------------------------------------------------------------------

    /**
     * The one path every capability takes. Phase 1 performs the host gate only (no shell call yet), so the pre and
     * post lines carry the gate's decision; an undeclared capability is refused with a single deny line.
     */
    fun dispatch(cap: String, op: String, target: String?, block: () -> Gate): Gate {
        val started = clock()
        if (cap !in DECLARED_CAPABILITIES) {
            audit.emit(sha256, session, cap, op, target, "pre", "deny", "host_capability_not_declared", 0, 0, started)
            return Gate(ok = false, error = "host_capability_not_declared", op = op)
        }
        val gate = try {
            block()
        } catch (e: RuntimeException) {
            val ended = clock()
            audit.emit(sha256, session, cap, op, target, "pre", "deny", "host_exception", 0, 0, started)
            audit.emit(sha256, session, cap, op, target, "post", "deny", "host_exception", 0, (ended - started).coerceAtLeast(0), ended)
            return Gate(ok = false, error = "host_exception", op = op)
        }
        val decision = if (gate.ok) "allow" else "deny"
        audit.emit(sha256, session, cap, op, target, "pre", decision, gate.error, 0, 0, started)
        val ended = clock()
        audit.emit(sha256, session, cap, op, target, "post", decision, gate.error, 0, (ended - started).coerceAtLeast(0), ended)
        return gate
    }

    fun gateCreate(plan: CreatePlan, host: Host): Gate =
        dispatch(CAP_SHELL, OP_CREATE, "${plan.width}x${plan.height}@${plan.dpi}") { hostGateCreate(plan, host) }

    fun gateLaunch(plan: LaunchPlan, host: Host): Gate =
        dispatch(CAP_SHELL, OP_LAUNCH, "displayId=${plan.displayId} pkg=${plan.packageName}") { hostGateLaunch(plan, host) }

    fun gateInput(plan: InputPlan, host: Host): Gate =
        dispatch(CAP_SHELL, OP_INPUT, "displayId=${plan.displayId} ${plan.gesture}") { hostGateInput(plan, host) }

    /** Phase 1 manifest does not declare adb.loopback, so this is refused as undeclared; phase 2 uses [hostGateLoopback]. */
    fun gateLoopback(hostLiteral: String?, port: Int, ownPort: Int): Gate =
        dispatch(CAP_LOOPBACK, OP_LOOPBACK, "port=$port") { hostGateLoopback(hostLiteral, port, ownPort) }

    companion object {
        const val MODULE = "wkadb"
        const val ABI = "wk-host/0"
        const val CAP_SHELL = "adb.shell"
        const val CAP_LOOPBACK = "adb.loopback"
        const val CAP_GUEST = "guest"
        const val OP_CREATE = "createDisplay"
        const val OP_LAUNCH = "launch"
        const val OP_INPUT = "input"
        const val OP_LOOPBACK = "loopback"
        const val OP_LOAD = "load"

        /** sha256 of wkadb_policy.wasm (25,905 bytes, import 0); the same digest is in experiments/wkadb-wasm/manifest.json. */
        const val PIN_SHA256 = "51c1ad764a25c1790c7f1b302cc48c76ca661dd7e88bee7a52bf6df2f9d0959d"
        const val PINNED_BYTES = 25_905
        const val PIN_MISMATCH = "pin_mismatch"
        const val GUEST_ASSET_MISSING = "guest_asset_missing"

        /** wk_host/0 phase 1 manifest declares adb.shell only; adb.loopback is absent = default DENY. */
        val DECLARED_CAPABILITIES: Set<String> = setOf(CAP_SHELL)

        /** Every bit the host may ever put on a virtual display (API 34+ mask = 28105). */
        val SAFE_MASK: Int = WkadbPolicy.FLAG_PUBLIC or WkadbPolicy.FLAG_SUPPORTS_TOUCH or WkadbPolicy.FLAG_OWN_CONTENT_ONLY or
            WkadbPolicy.FLAG_ROTATES_WITH_CONTENT or WkadbPolicy.FLAG_DESTROY_CONTENT_ON_REMOVAL or WkadbPolicy.FLAG_TRUSTED or
            WkadbPolicy.FLAG_OWN_DISPLAY_GROUP or WkadbPolicy.FLAG_TOUCH_FEEDBACK_DISABLED or WkadbPolicy.FLAG_OWN_FOCUS

        private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
        private val ACTIVITY_NAME = Regex("^[A-Za-z0-9_.$]+$")

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = "0123456789abcdef"
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xff
                sb.append(hex[v ushr 4]).append(hex[v and 0x0f])
            }
            return sb.toString()
        }

        /** Verifies [bytes] (already in memory) against [pin] and keeps that same array; a mismatch is refused and audited. */
        fun load(
            bytes: ByteArray,
            pin: String = PIN_SHA256,
            clock: () -> Long = System::currentTimeMillis,
            session: String = "s1",
            audit: CapabilityAudit = CapabilityAudit(clock),
        ): Loaded {
            val digest = sha256Hex(bytes)
            if (digest != pin.lowercase() || bytes.size != PINNED_BYTES) {
                audit.emit(digest, session, CAP_GUEST, OP_LOAD, MODULE, "post", "deny", PIN_MISMATCH)
                return Loaded(null, PIN_MISMATCH, digest)
            }
            val host = WkadbGuestHost(bytes, digest, clock, session, audit)
            audit.emit(digest, session, CAP_GUEST, OP_LOAD, MODULE, "post", "allow", null)
            return Loaded(host, null, digest)
        }

        /** Reads the asset exactly once ([readOnce]) and checks the pin on those bytes only. */
        fun loadFrom(
            readOnce: () -> ByteArray,
            pin: String = PIN_SHA256,
            clock: () -> Long = System::currentTimeMillis,
            session: String = "s1",
            audit: CapabilityAudit = CapabilityAudit(clock),
        ): Loaded = load(readOnce(), pin, clock, session, audit)

        // ---- host-side gates (ports of host_adapter.mjs) ---------------------------------------------------------

        fun hostCanonicalFlags(sdkInt: Int): Int? = WkadbPolicy.displayFlags(sdkInt)

        private fun refusal(host: Host): String? = when {
            !host.enabled -> "host_owner_off"
            host.uid != WkadbPolicy.SHELL_UID -> "host_shell_uid_required"
            host.expectedGeneration != null && host.generation != host.expectedGeneration -> "host_generation_stale"
            else -> null
        }

        private fun denied(error: String, op: String) = Gate(ok = false, error = error, op = op)

        fun hostGateCreate(plan: CreatePlan, host: Host): Gate {
            refusal(host)?.let { return denied(it, OP_CREATE) }
            val canon = hostCanonicalFlags(host.sdkInt) ?: return denied("host_unsupported_sdk", OP_CREATE)
            if ((plan.flags and SAFE_MASK.inv()) != 0 || (plan.flags and WkadbPolicy.FORBIDDEN_FLAGS) != 0)
                return denied("host_flag_mask_violation", OP_CREATE)
            if ((plan.flags and WkadbPolicy.FLAG_TRUSTED) == 0) return denied("host_trusted_required", OP_CREATE)
            if (plan.flags != canon) return denied("host_flag_mismatch", OP_CREATE)
            if (plan.width !in WkadbPolicy.MIN_DIMENSION..WkadbPolicy.MAX_DIMENSION ||
                plan.height !in WkadbPolicy.MIN_DIMENSION..WkadbPolicy.MAX_DIMENSION ||
                plan.dpi !in WkadbPolicy.MIN_DPI..WkadbPolicy.MAX_DPI ||
                plan.ttlSec !in WkadbPolicy.MIN_TTL_SEC..WkadbPolicy.MAX_TTL_SEC)
                return denied("host_range_violation", OP_CREATE)
            if (host.activeDisplays.size >= WkadbPolicy.MAX_DISPLAYS) return denied("host_display_limit", OP_CREATE)
            return Gate(ok = true, op = OP_CREATE, width = plan.width, height = plan.height, dpi = plan.dpi, flags = canon, ttlSec = plan.ttlSec)
        }

        fun hostGateLaunch(plan: LaunchPlan, host: Host): Gate {
            refusal(host)?.let { return denied(it, OP_LAUNCH) }
            if (plan.displayId <= 0 || plan.displayId !in host.activeDisplays) return denied("host_display_refused", OP_LAUNCH)
            if (!plan.explicitComponentOnly) return denied("host_implicit_intent_refused", OP_LAUNCH)
            if (!PACKAGE_NAME.matches(plan.packageName)) return denied("host_bad_package", OP_LAUNCH)
            if (WkadbPolicy.looksFinancial(plan.packageName)) return denied("sensitive_app_refused", OP_LAUNCH)
            if (!plan.component.startsWith(plan.packageName + "/")) return denied("host_component_mismatch", OP_LAUNCH)
            val activity = plan.component.substring(plan.packageName.length + 1)
            if (!ACTIVITY_NAME.matches(activity)) return denied("host_bad_component", OP_LAUNCH)
            return Gate(ok = true, op = OP_LAUNCH, displayId = plan.displayId,
                argv = hostBuildLaunchArgv(plan.displayId, plan.component))
        }

        /** The final argv is built here from the validated structured intent — never from a guest string. */
        fun hostBuildLaunchArgv(displayId: Int, component: String): List<String> = listOf(
            "am", "start", "--display", "$displayId", "--user", "current",
            "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-n", component)

        fun hostGateInput(plan: InputPlan, host: Host): Gate {
            refusal(host)?.let { return denied(it, OP_INPUT) }
            if (plan.displayId <= 0 || plan.displayId !in host.activeDisplays) return denied("host_display_refused", OP_INPUT)
            val d = plan.displayId.toString()
            val args = plan.args
            return when (plan.gesture) {
                "tap" -> if (args.size == 2 && args.all { it in 0..4096 })
                    Gate(ok = true, op = OP_INPUT, displayId = plan.displayId,
                        argv = listOf("input", "-d", d, "tap", args[0].toString(), args[1].toString()))
                else denied("host_bad_gesture", OP_INPUT)
                "swipe" -> if (args.size == 5 && args.take(4).all { it in 0..4096 } && args[4] in 1..10000)
                    Gate(ok = true, op = OP_INPUT, displayId = plan.displayId,
                        argv = listOf("input", "-d", d, "swipe") + args.map { it.toString() })
                else denied("host_bad_gesture", OP_INPUT)
                "keyevent" -> if (args.size == 1 && args[0] in 1..400)
                    Gate(ok = true, op = OP_INPUT, displayId = plan.displayId,
                        argv = listOf("input", "-d", d, "keyevent", args[0].toString()))
                else denied("host_bad_gesture", OP_INPUT)
                else -> denied("host_bad_gesture", OP_INPUT)
            }
        }

        /** Phase 2 only: literal IPv4 loopback, port from the host's own NSD record (no DNS, no caller host/port). */
        fun hostGateLoopback(hostLiteral: String?, port: Int, ownPort: Int): Gate {
            if (hostLiteral != "127.0.0.1") return denied("host_loopback_literal_required", OP_LOOPBACK)
            if (port !in 1..65535) return denied("host_bad_port", OP_LOOPBACK)
            if (port != ownPort) return denied("host_port_not_own_service", OP_LOOPBACK)
            return Gate(ok = true, op = OP_LOOPBACK, endpoint = "127.0.0.1:$port")
        }

        // ---- wkadb_status / wkadb_create decision path (default OFF) ----------------------------------------------

        fun guestErrorMessage(code: String?): String = when (code) {
            PIN_MISMATCH -> "The wkadb WASM guest does not match its pinned sha256; the guest host is refused."
            GUEST_ASSET_MISSING -> "The wkadb WASM guest asset is missing; the guest host is refused."
            "host_owner_off" -> "wkadb is off (owner_opt_in_off); only the phone owner can turn it on in the AppBot app."
            "host_shell_uid_required" -> "The host shell must run as uid 2000; this uid is refused."
            "host_generation_stale" -> "The owner switch changed while the call was in flight; retry from the current state."
            "host_unsupported_sdk" -> "wkadb needs Android 13 (API 33) or newer."
            "host_flag_mask_violation" -> "The display flags carry a bit the host never sets (SECURE/ALWAYS_UNLOCKED/...); refused."
            "host_trusted_required" -> "The display flags must include TRUSTED; refused."
            "host_flag_mismatch" -> "The display flags do not equal the host's canonical mask for this API level; refused."
            "host_range_violation" -> "width/height 480..2560, dpi 120..640, ttlSec 30..900; refused instead of clamping."
            "host_display_limit" -> "wkadb allows only one virtual display at a time; close the active one first."
            "host_display_refused" -> "displayId must be an active wkadb display (> 0); the phone's main display (0) is never used."
            "host_implicit_intent_refused" -> "Only an explicit component launched by the host itself is allowed."
            "host_bad_package" -> "packageName must be an exact Android package name."
            "host_component_mismatch" -> "component must be <packageName>/<activity> of the same package."
            "host_bad_component" -> "component activity must be a plain Android class name."
            "host_bad_gesture" -> "input must be tap (2 coords), swipe (5 numbers) or keyevent (1..400)."
            "host_loopback_literal_required" -> "Only the literal 127.0.0.1 is allowed; hostnames and other addresses are refused."
            "host_bad_port" -> "port must be 1..65535."
            "host_port_not_own_service" -> "The port must be the host's own NSD-discovered port."
            "host_capability_not_declared" -> "This capability is not declared in the phase 1 manifest; default DENY."
            "host_exception" -> "The host gate failed closed."
            else -> code ?: "wkadb refused"
        }

        private fun refusal(code: String, message: String) = JSONObject()
            .put("ok", false).put("decision", "deny").put("error", code).put("message", message)

        private fun refusal(r: WkadbPolicy.Refusal) = refusal(r.code, r.message)

        /**
         * `wkadb_status` decision. Default OFF: with no guest host ([guest] null and no [guestError]) the existing
         * [WkadbPolicy.statusObject] answers unchanged. With a loaded host the same status is returned with the
         * verified (id, sha256) stamped on it; a pin/asset error refuses before any status is reported.
         */
        fun decideStatus(facts: Facts, guest: WkadbGuestHost? = null, guestError: String? = null, args: JSONObject = JSONObject()): JSONObject {
            if (args.length() != 0) return refusal("invalid_arguments", "wkadb_status takes no arguments.")
            if (guestError != null) return refusal(guestError, guestErrorMessage(guestError))
            val status = WkadbPolicy.statusObject(
                enabled = facts.enabled,
                sdkInt = facts.sdkInt,
                shizuku = WkadbPolicy.ShizukuStatus(installed = facts.shizuku.installed, running = facts.shizuku.running,
                    permission = if (facts.shizuku.permissionGranted) "granted" else "unknown",
                    detection = facts.shizukuDetection),
                shell = WkadbPolicy.ShellStatus(uid = facts.shellUid,
                    trustedDisplayPermission = if (facts.trustedDisplayGranted) "granted" else "unknown"),
                reboot = WkadbPolicy.RebootStatus(expired = facts.rebootExpired),
                provider = facts.provider,
                lastCloseReason = facts.lastCloseReason,
            )
            if (guest != null) status.put("guestHost", guest.describe())
            return status
        }

        /**
         * `wkadb_create` decision — decision only, no shell call in this build.
         * 1) [WkadbPolicy.createRequest] and [WkadbPolicy.createRefusal] (the existing Kotlin policy, unchanged);
         * 2) when a pinned guest host is loaded, [WkadbGuestHost.gateCreate] re-checks the plan and every call writes
         *    its pre/post audit lines; without the guest host opt-in the Kotlin decision stands alone.
         */
        fun decideCreate(facts: Facts, guest: WkadbGuestHost? = null, guestError: String? = null, args: JSONObject = JSONObject()): JSONObject {
            if (guestError != null) return refusal(guestError, guestErrorMessage(guestError))
            val raw = LinkedHashMap<String, Any?>()
            val keys = args.keys()
            while (keys.hasNext()) { val k = keys.next(); raw[k] = args.opt(k) }
            val (maybeReq, bad) = WkadbPolicy.createRequest(raw)
            if (bad != null) return refusal(bad)
            val req = maybeReq ?: return refusal("invalid_arguments", "wkadb_create takes only width, height, dpi and ttlSec.")
            val policy = WkadbPolicy.createRefusal(
                enabled = facts.enabled, sdkInt = facts.sdkInt, shizuku = facts.shizuku,
                rebootExpired = facts.rebootExpired, shellUid = facts.shellUid,
                trustedDisplayGranted = facts.trustedDisplayGranted, screenLocked = facts.screenLocked,
                financialForeground = facts.financialForeground, activeDisplays = facts.activeDisplays.size,
                playBuild = facts.playBuild,
            )
            if (policy != null) {
                guest?.dispatch(CAP_SHELL, OP_CREATE, "${req.width}x${req.height}@${req.dpi}") {
                    Gate(ok = false, error = policy.code, op = OP_CREATE)
                }
                return refusal(policy)
            }
            val flags = WkadbPolicy.displayFlags(facts.sdkInt)
                ?: return refusal(WkadbPolicy.Refusal("unsupported_sdk", guestErrorMessage("host_unsupported_sdk")))
            val plan = CreatePlan(req.width, req.height, req.dpi, flags, req.ttlSec)
            val gate = guest?.gateCreate(plan, facts.host()) ?: hostGateCreate(plan, facts.host())
            if (!gate.ok) return refusal(gate.error ?: "host_refused", guestErrorMessage(gate.error))
            val allow = JSONObject().put("ok", true).put("decision", "allow").put("op", OP_CREATE)
                .put("width", gate.width).put("height", gate.height).put("dpi", gate.dpi)
                .put("flags", gate.flags).put("ttlSec", gate.ttlSec)
                .put("flagNames", JSONArray(WkadbPolicy.flagNames(facts.sdkInt)))
                .put("executed", false)
                .put("note", "decision only: the shell service that creates the display is not wired in this build")
            if (guest != null) allow.put("guestHost", guest.describe())
            return allow
        }
    }
}

/**
 * One append-only capability audit (JSONL) written only by [WkadbGuestHost.dispatch].
 * Only the fixed fields below are recorded — never arguments, request bodies, screen content, secrets or keys.
 * [onLine] receives each line once (Android appends it to a private app file opened in append mode); there is no
 * remove or rewrite path, and seq only grows.
 */
internal class CapabilityAudit(
    private val clock: () -> Long = System::currentTimeMillis,
    private val onLine: (String) -> Unit = {},
) {
    private val lock = Any()
    private var lastSeq = 0L
    private val recorded = ArrayList<String>()

    val seq: Long get() = synchronized(lock) { lastSeq }

    /** Snapshot of every line written, in order. */
    val lines: List<String> get() = synchronized(lock) { recorded.toList() }

    fun emit(
        sha256: String,
        session: String,
        cap: String,
        op: String,
        target: String?,
        phase: String,
        decision: String,
        err: String? = null,
        bytes: Int = 0,
        ms: Long = 0,
        ts: Long = clock(),
    ): String = synchronized(lock) {
        lastSeq += 1
        val line = buildString {
            append("{\"seq\":").append(lastSeq)
            append(",\"ts\":").append(ts)
            append(",\"module\":\"").append(WkadbGuestHost.MODULE).append('"')
            append(",\"sha256\":").append(quote(sha256))
            append(",\"session\":").append(quote(session))
            append(",\"cap\":").append(quote(cap))
            append(",\"op\":").append(quote(op))
            append(",\"target\":").append(if (target == null) "null" else quote(capTarget(target)))
            append(",\"phase\":").append(quote(phase))
            append(",\"decision\":").append(quote(decision))
            append(",\"err\":").append(if (err == null) "null" else quote(err))
            append(",\"bytes\":").append(bytes.coerceAtLeast(0))
            append(",\"ms\":").append(ms.coerceAtLeast(0))
            append('}')
        }
        recorded.add(line)
        onLine(line)
        line
    }

    private fun capTarget(s: String): String = if (s.length <= MAX_TARGET) s else s.substring(0, MAX_TARGET)

    /** JSON string literal; control characters and U+2028/U+2029 are escaped so one record is always one line. */
    private fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) when {
            ch == '"' -> sb.append("\\\"")
            ch == '\\' -> sb.append("\\\\")
            ch == '\n' -> sb.append("\\n")
            ch == '\r' -> sb.append("\\r")
            ch == '\t' -> sb.append("\\t")
            ch == '\b' -> sb.append("\\b")
            ch == '\u000C' -> sb.append("\\f")
            ch < ' ' || ch == '\u2028' || ch == '\u2029' -> sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
            else -> sb.append(ch)
        }
        sb.append('"')
        return sb.toString()
    }

    companion object {
        const val MAX_TARGET = 256
    }
}
