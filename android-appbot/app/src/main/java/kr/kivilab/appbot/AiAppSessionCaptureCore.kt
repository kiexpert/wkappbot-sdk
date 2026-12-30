package kr.kivilab.appbot

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure Kotlin/JVM core of the opt-in AI app screen-session capture.
 *
 * When the owner turns capture on and registers a package in the allowlist, the accessibility
 * service feeds window-state / window-content events here. The core debounces the burst (a
 * trailing debounce keeps the settled snapshot after streaming stops), normalizes the tree text
 * (whitespace collapsed, blanks and punctuation dropped, duplicates removed, bounded size),
 * hashes it and appends one local JSONL line per changed snapshot under the app's private files
 * directory. Nothing leaves the phone: there is no network, no audio, no screenshot pixels.
 *
 * Privacy guards run BEFORE any hashing or writing:
 *  - opt-in OFF by default -> every call is ignored, no file is created;
 *  - package allowlist (empty by default) and a hard-denied system/settings/own-package list;
 *  - FLAG_SECURE window, any password field, sensitive OTP/payment/auth view ids or short labels
 *    -> the whole snapshot is skipped and only a `skipped_secure` style counter moves;
 *  - editable field values are never read into the normalized text;
 *  - `metadata_only` mode (default) writes hash + counts only, never screen text.
 *
 * No Android imports here: the same source is compiled by the JVM host (jvmhost) and covered by
 * plain JVM unit tests (AiAppSessionCaptureTest).
 */

/** What a recorded line may carry besides the hash and counts. */
enum class AiAppCaptureMode(val wire: String) {
    /** Hash, package, event type, seq, node count and flags only: no screen text at all. */
    METADATA_ONLY("metadata_only"),
    /** Adds a bounded, whitespace-collapsed, deduplicated `summary_text` of non-input node text. */
    SUMMARY("summary");

    companion object {
        fun parse(raw: String?): AiAppCaptureMode =
            entries.firstOrNull { it.wire == raw?.trim()?.lowercase() } ?: METADATA_ONLY
    }
}

/**
 * Package allowlist rules. The owner registers the AI app packages they want (for example a
 * chat app such as `com.pickle.client` or any other assistant app); nothing is guessed or
 * hardcoded as allowed. System settings, the Play Store, Google Play services and AppBot's own
 * package can never be allowlisted.
 */
object AiAppAllowlist {
    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    /** Never captured, even if someone tries to allowlist them. */
    val HARD_DENIED: Set<String> = setOf(
        "com.android.settings",
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.android.keychain",
        "com.android.vending",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.inputmethod.latin",
        "kr.kivilab.appbot",
    )
    private val HARD_DENIED_PREFIXES = listOf("com.google.android.gms", "com.android.settings")

    fun isHardDenied(pkg: String): Boolean {
        val p = pkg.trim().lowercase()
        return p in HARD_DENIED || HARD_DENIED_PREFIXES.any { p == it || p.startsWith("$it.") }
    }

    /** Canonical package name, or null when it is not a valid, capturable package. */
    fun normalize(raw: String?): String? {
        val p = raw?.trim()?.lowercase() ?: return null
        if (p.isEmpty() || p.length > 128 || !PACKAGE.matches(p)) return null
        if (isHardDenied(p)) return null
        return p
    }

    /** Reads the stored comma/newline separated allowlist; invalid and denied entries are dropped. */
    fun parse(stored: String?): Set<String> =
        stored.orEmpty().split(',', '\n', ';').mapNotNull { normalize(it) }.toSortedSet()

    /** Storage form for the prefs string. */
    fun store(entries: Set<String>): String = entries.mapNotNull { normalize(it) }.sorted().joinToString(",")

    /** Adds one package; null when the text is not a valid, capturable package name. */
    fun add(existing: Set<String>, raw: String?): Set<String>? {
        val p = normalize(raw) ?: return null
        return (existing + p).toSortedSet()
    }

    fun remove(existing: Set<String>, raw: String?): Set<String> {
        val p = raw?.trim()?.lowercase() ?: return existing
        return (existing - p).toSortedSet()
    }
}

/** Capture settings. Defaults are the fail-closed ones: OFF, empty allowlist, metadata only. */
data class AiAppCaptureConfig(
    val enabled: Boolean = false,
    val allowlist: Set<String> = emptySet(),
    val debounceMs: Long = AiAppSessionCaptureCore.DEFAULT_DEBOUNCE_MS,
    val mode: AiAppCaptureMode = AiAppCaptureMode.METADATA_ONLY,
    val maxFileBytes: Long = AiAppSessionCaptureCore.DEFAULT_MAX_FILE_BYTES,
    val maxRotatedFiles: Int = AiAppSessionCaptureCore.DEFAULT_MAX_ROTATED_FILES,
    val maxSummaryChars: Int = AiAppSessionCaptureCore.DEFAULT_MAX_SUMMARY_CHARS,
)

/** One accessibility node as the Android adapter hands it over (text already ScreenSecret-scrubbed). */
data class A11yScreenNode(
    val text: String = "",
    val desc: String = "",
    val id: String = "",
    val editable: Boolean = false,
    val password: Boolean = false,
)

/** A bounded snapshot of one window, read only after the debounce settled. */
data class ScreenSnapshot(
    val packageName: String?,
    val windowId: Int = -1,
    /** FLAG_SECURE or another host-known secure surface: never hashed or recorded. */
    val isSecureWindow: Boolean = false,
    val nodes: List<A11yScreenNode> = emptyList(),
    /** True when the adapter walk hit its node/depth budget before the tree ended. */
    val truncated: Boolean = false,
)

/** Result of feeding one event or settling the debounce. */
sealed class CaptureDecision {
    data class Ignored(val reason: String) : CaptureDecision()
    /** Debounce armed/re-armed: re-post the timer for [delayMs], then call [AiAppSessionCaptureCore.settle]. */
    data class Schedule(val delayMs: Long) : CaptureDecision()
    data class Skipped(val reason: String) : CaptureDecision()
    data class Captured(
        val seq: Long,
        val tsMs: Long,
        val packageName: String,
        val eventType: String,
        val textSha256: String,
        val nodeCount: Int,
        val truncated: Boolean,
        val summaryWritten: Boolean,
    ) : CaptureDecision()
}

/**
 * Bounded, local-only JSONL writer: one file plus at most [maxRotatedFiles] rotations, each
 * capped at [maxFileBytes]. A line larger than the cap is refused instead of written oversized.
 */
class AiAppSessionJsonlWriter(
    private val dir: File,
    val fileName: String = DEFAULT_FILE_NAME,
    val maxFileBytes: Long = AiAppSessionCaptureCore.DEFAULT_MAX_FILE_BYTES,
    val maxRotatedFiles: Int = AiAppSessionCaptureCore.DEFAULT_MAX_ROTATED_FILES,
) {
    init {
        require(maxFileBytes > 0) { "maxFileBytes must be positive" }
        require(maxRotatedFiles >= 0) { "maxRotatedFiles must not be negative" }
    }

    private val currentFile: File get() = File(dir, fileName)

    @Synchronized fun appendLine(line: String): Boolean {
        val payload = (line + "\n").toByteArray(Charsets.UTF_8)
        if (payload.size > maxFileBytes) return false
        return try {
            if (!dir.exists() && !dir.mkdirs()) return false
            val f = currentFile
            if (f.exists() && f.length() + payload.size > maxFileBytes) rotateLocked()
            FileOutputStream(f, true).use { it.write(payload) }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun rotateLocked() {
        val f = currentFile
        if (maxRotatedFiles == 0) {
            if (f.exists()) f.delete()
            return
        }
        // fileName.1 is the newest rotation; the oldest at maxRotatedFiles is dropped first.
        File(dir, "$fileName.$maxRotatedFiles").delete()
        for (i in maxRotatedFiles - 1 downTo 1) {
            val from = File(dir, "$fileName.$i")
            if (from.exists()) from.renameTo(File(dir, "$fileName.${i + 1}"))
        }
        if (f.exists()) f.renameTo(File(dir, "$fileName.1"))
        if (f.exists()) f.delete()
    }

    @Synchronized fun currentBytes(): Long = currentFile.takeIf { it.exists() }?.length() ?: 0L

    @Synchronized fun rotatedCount(): Int = (1..maxRotatedFiles).count { File(dir, "$fileName.$it").exists() }

    @Synchronized fun totalBytes(): Long =
        currentBytes() + (1..maxRotatedFiles).sumOf { i -> File(dir, "$fileName.$i").takeIf { it.exists() }?.length() ?: 0L }

    /** The seq of the last line already on disk (0 when there is none), so a new process keeps seq monotonic. */
    @Synchronized fun lastSeq(): Long {
        val f = currentFile
        if (!f.exists()) return 0L
        return try {
            val last = f.readLines(Charsets.UTF_8).lastOrNull { it.isNotBlank() } ?: return 0L
            JSONObject(last).optLong("seq", 0L)
        } catch (_: Exception) {
            0L
        }
    }

    @Synchronized fun clearAll() {
        currentFile.delete()
        for (i in 1..maxRotatedFiles) File(dir, "$fileName.$i").delete()
    }

    companion object {
        const val DEFAULT_FILE_NAME = "a11y_session.jsonl"
    }
}

class AiAppSessionCaptureCore(
    private val writer: AiAppSessionJsonlWriter,
    initialConfig: AiAppCaptureConfig = AiAppCaptureConfig(),
    initialSeq: Long = 0L,
) {
    @Volatile private var config: AiAppCaptureConfig = sanitize(initialConfig)

    private var lastSeq = initialSeq
    private var records = 0L
    private var lastRecordAtMs = 0L
    private var debouncedEvents = 0L
    private var skippedNotAllowlisted = 0L
    private var skippedEventType = 0L
    private var skippedSecureWindow = 0L
    private var skippedPasswordField = 0L
    private var skippedSensitiveScreen = 0L
    private var skippedDuplicate = 0L
    private var skippedEmpty = 0L
    private var skippedNoTree = 0L
    private var writeFailures = 0L

    private val lastHashByPackage = HashMap<String, String>()
    private var pendingPackage: String? = null
    private var pendingEventType: String? = null
    private var pendingDueAtMs = 0L

    /** Applies new settings in place; turning capture off (or on fresh) drops any pending debounce and the duplicate memory. */
    @Synchronized fun updateConfig(next: AiAppCaptureConfig) {
        val wasEnabled = config.enabled
        config = sanitize(next)
        if (!config.enabled || !wasEnabled) {
            pendingPackage = null
            pendingEventType = null
            pendingDueAtMs = 0L
            lastHashByPackage.clear()
        }
    }

    @Synchronized fun currentConfig(): AiAppCaptureConfig = config

    /** True when [packageName] is a valid, capturable package currently on the allowlist. */
    @Synchronized fun isAllowlisted(packageName: String?): Boolean {
        val pkg = AiAppAllowlist.normalize(packageName) ?: return false
        return pkg in config.allowlist
    }

    /**
     * Called for every accessibility event BEFORE any tree is read. Cheap and side-effect free on
     * the tree: it only validates the opt-in switch, event type and allowlist, then arms the
     * trailing debounce. Never reads the screen.
     */
    @Synchronized fun onEvent(tsMs: Long, packageName: String?, eventType: String): CaptureDecision {
        if (!config.enabled) return CaptureDecision.Ignored(REASON_DISABLED)
        val type = canonicalEventType(eventType) ?: run {
            skippedEventType++
            return CaptureDecision.Ignored(REASON_EVENT_TYPE)
        }
        val pkg = AiAppAllowlist.normalize(packageName)
        if (pkg == null || pkg !in config.allowlist) {
            skippedNotAllowlisted++
            return CaptureDecision.Ignored(REASON_NOT_ALLOWLISTED)
        }
        pendingPackage = pkg
        pendingEventType = type
        pendingDueAtMs = tsMs + config.debounceMs
        debouncedEvents++
        return CaptureDecision.Schedule(config.debounceMs)
    }

    /**
     * Called when the debounce timer fires: [read] is invoked at most once, only when the screen
     * has been quiet for the whole debounce window, and only after the package passed again.
     */
    @Synchronized fun settle(tsMs: Long, read: () -> ScreenSnapshot?): CaptureDecision {
        if (!config.enabled) return CaptureDecision.Ignored(REASON_DISABLED)
        val pendingPkg = pendingPackage ?: return CaptureDecision.Ignored(REASON_NO_PENDING)
        val pendingType = pendingEventType ?: EVENT_WINDOW_CONTENT_CHANGED
        if (tsMs < pendingDueAtMs) return CaptureDecision.Schedule(pendingDueAtMs - tsMs)
        pendingPackage = null
        pendingEventType = null
        pendingDueAtMs = 0L

        val snapshot = read() ?: run {
            skippedNoTree++
            return CaptureDecision.Skipped(REASON_NO_TREE)
        }
        val snapPkg = snapshot.packageName?.trim()?.lowercase().orEmpty()
        val pkg = if (snapPkg.isEmpty()) pendingPkg else (AiAppAllowlist.normalize(snapPkg) ?: "")
        if (pkg.isEmpty() || pkg !in config.allowlist) {
            skippedNotAllowlisted++
            return CaptureDecision.Skipped(REASON_NOT_ALLOWLISTED)
        }

        // Hard privacy guards: nothing of this screen is hashed or written, only a counter moves.
        if (snapshot.isSecureWindow) {
            skippedSecureWindow++
            return CaptureDecision.Skipped(REASON_SECURE_WINDOW)
        }
        if (snapshot.nodes.any { it.password }) {
            skippedPasswordField++
            return CaptureDecision.Skipped(REASON_PASSWORD_FIELD)
        }
        val sensitive = sensitiveReason(snapshot.nodes)
        if (sensitive != null) {
            skippedSensitiveScreen++
            return CaptureDecision.Skipped(sensitive)
        }

        val normalized = normalizeNodes(snapshot.nodes, config.maxSummaryChars)
        if (normalized.full.isEmpty()) {
            skippedEmpty++
            return CaptureDecision.Skipped(REASON_EMPTY_SNAPSHOT)
        }
        val hash = sha256Hex(normalized.full)
        if (lastHashByPackage[pkg] == hash) {
            skippedDuplicate++
            return CaptureDecision.Skipped(REASON_DUPLICATE_HASH)
        }

        val seq = lastSeq + 1
        val truncated = snapshot.truncated || normalized.truncated
        val summary: String? = if (config.mode == AiAppCaptureMode.SUMMARY) normalized.stored else null
        val record = JSONObject()
            .put("schema", SCHEMA)
            .put("ts_ms", tsMs)
            .put("pkg", pkg)
            .put("event_type", pendingType)
            .put("seq", seq)
            .put("text_sha256", hash)
            .put("node_count", snapshot.nodes.size)
            .put("truncated", truncated)
        if (summary != null) record.put("summary_text", summary)
        if (!writer.appendLine(record.toString())) {
            writeFailures++
            return CaptureDecision.Skipped(REASON_WRITE_FAILED)
        }
        lastSeq = seq
        lastHashByPackage[pkg] = hash
        records++
        lastRecordAtMs = tsMs
        return CaptureDecision.Captured(seq, tsMs, pkg, pendingType, hash, snapshot.nodes.size, truncated, summary != null)
    }

    /** Counters and settings only: never screen text, never a hash. Safe for an MCP status reply. */
    @Synchronized fun statusJson(): JSONObject {
        val cfg = config
        val skippedSecure = skippedSecureWindow + skippedPasswordField + skippedSensitiveScreen
        return JSONObject()
            .put("schema", SCHEMA)
            .put("enabled", cfg.enabled)
            .put("mode", cfg.mode.wire)
            .put("allowlist", JSONArray(cfg.allowlist.sorted()))
            .put("debounce_ms", cfg.debounceMs)
            .put("max_file_bytes", writer.maxFileBytes)
            .put("max_rotated_files", writer.maxRotatedFiles)
            .put("file_name", writer.fileName)
            .put("records", records)
            .put("seq", lastSeq)
            .put("last_record_ts_ms", lastRecordAtMs)
            .put("file_bytes", writer.currentBytes())
            .put("rotated_files", writer.rotatedCount())
            .put("pending", pendingPackage != null)
            .put("debounced_events", debouncedEvents)
            .put("skipped_secure", skippedSecure)
            .put("skipped_secure_window", skippedSecureWindow)
            .put("skipped_password_field", skippedPasswordField)
            .put("skipped_sensitive_screen", skippedSensitiveScreen)
            .put("skipped_not_allowlisted", skippedNotAllowlisted)
            .put("skipped_event_type", skippedEventType)
            .put("skipped_duplicate", skippedDuplicate)
            .put("skipped_empty", skippedEmpty)
            .put("skipped_no_tree", skippedNoTree)
            .put("write_failures", writeFailures)
            .put("contentIncluded", false)
            .put("localOnly", true)
    }

    // ---- normalization & guards ------------------------------------------------------------------------------------

    private class Normalized(val full: String, val stored: String, val truncated: Boolean)

    /**
     * One normalized text from a node list. WebView-heavy chat apps expose many blank, decorative
     * and repeated nodes: blanks and punctuation-only strings are dropped, whitespace runs (including
     * zero-width characters) collapse to one space, duplicates collapse to the first occurrence, and
     * the result is bounded by [MAX_NODE_TEXT_CHARS] per node and [maxSummaryChars] overall.
     * Editable field values (drafts, OTP/password boxes) are never read.
     */
    private fun normalizeNodes(nodes: List<A11yScreenNode>, maxSummaryChars: Int): Normalized {
        val unique = LinkedHashSet<String>()
        var cut = false
        var total = 0
        loop@ for (n in nodes) {
            if (n.password || n.editable) continue
            for (raw in arrayOf(n.text, n.desc)) {
                val collapsed = collapseWhitespace(raw)
                if (collapsed.isEmpty() || !meaningful(collapsed)) continue
                val bounded = if (collapsed.length > MAX_NODE_TEXT_CHARS) {
                    cut = true
                    collapsed.take(MAX_NODE_TEXT_CHARS)
                } else collapsed
                if (bounded in unique) continue
                if (total + bounded.length + 1 > MAX_FULL_TEXT_CHARS) {
                    cut = true
                    break@loop
                }
                unique.add(bounded)
                total += bounded.length + 1
            }
        }
        val full = unique.joinToString("\n")
        val cap = maxSummaryChars.coerceAtLeast(1)
        val stored = if (full.length > cap) {
            cut = true
            full.take(cap)
        } else full
        return Normalized(full, stored, cut)
    }

    /** OTP / payment / auth screen heuristics over view ids and short labels; errs toward skipping. */
    private fun sensitiveReason(nodes: List<A11yScreenNode>): String? {
        for (n in nodes) {
            val id = n.id.lowercase()
            if (id.isNotEmpty() && SENSITIVE_ID_TOKENS.any { id.contains(it) }) return REASON_SENSITIVE_VIEW_ID
        }
        for (n in nodes) {
            if (looksSensitiveLabel(n.text) || looksSensitiveLabel(n.desc)) return REASON_SENSITIVE_LABEL
        }
        return null
    }

    private fun looksSensitiveLabel(raw: String): Boolean {
        val s = collapseWhitespace(raw).lowercase()
        if (s.isEmpty() || s.length > SENSITIVE_LABEL_MAX_CHARS) return false
        return SENSITIVE_LABEL_WORDS.any { s.contains(it) }
    }

    private fun collapseWhitespace(raw: String): String = raw.replace(WHITESPACE, " ").trim()

    private fun meaningful(s: String): Boolean = s.any { it.isLetterOrDigit() }

    private fun canonicalEventType(raw: String): String? = when (raw.trim().lowercase()) {
        EVENT_WINDOW_CONTENT_CHANGED, "type_window_content_changed" -> EVENT_WINDOW_CONTENT_CHANGED
        EVENT_WINDOW_STATE_CHANGED, "type_window_state_changed" -> EVENT_WINDOW_STATE_CHANGED
        else -> null
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            out.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return out.toString()
    }

    companion object {
        const val SCHEMA = "wk_a11y_session/v1"

        // Pref keys (the Android host stores them in the app's default prefs file).
        const val KEY_PREFIX = "ai_app_session_capture/"
        const val KEY_ENABLED = "ai_app_session_capture/enabled"
        const val KEY_ALLOWLIST = "ai_app_session_capture/allowlist"
        const val KEY_MODE = "ai_app_session_capture/mode"
        const val KEY_DEBOUNCE_MS = "ai_app_session_capture/debounce_ms"
        const val KEY_MAX_FILE_BYTES = "ai_app_session_capture/max_file_bytes"
        const val KEY_MAX_ROTATED_FILES = "ai_app_session_capture/max_rotated_files"

        const val EVENT_WINDOW_STATE_CHANGED = "window_state_changed"
        const val EVENT_WINDOW_CONTENT_CHANGED = "window_content_changed"

        const val DEFAULT_DEBOUNCE_MS = 400L
        const val DEFAULT_MAX_FILE_BYTES = 256L * 1024
        const val DEFAULT_MAX_ROTATED_FILES = 3
        const val DEFAULT_MAX_SUMMARY_CHARS = 512
        /** Bounded tree walk of the Android adapter: nodes visited and depth before the walk marks truncated. */
        const val DEFAULT_MAX_NODES = 1500
        const val DEFAULT_MAX_DEPTH = 24
        const val MAX_NODE_TEXT_CHARS = 2048
        /** Hard cap on the normalized text that is hashed for one snapshot (bounded CPU even on huge trees). */
        const val MAX_FULL_TEXT_CHARS = 32_768
        const val SENSITIVE_LABEL_MAX_CHARS = 48

        const val REASON_DISABLED = "disabled"
        const val REASON_EVENT_TYPE = "event_type"
        const val REASON_NOT_ALLOWLISTED = "not_allowlisted"
        const val REASON_NO_PENDING = "no_pending"
        const val REASON_NO_TREE = "no_tree"
        const val REASON_SECURE_WINDOW = "secure_window"
        const val REASON_PASSWORD_FIELD = "password_field"
        const val REASON_SENSITIVE_VIEW_ID = "sensitive_view_id"
        const val REASON_SENSITIVE_LABEL = "sensitive_label"
        const val REASON_EMPTY_SNAPSHOT = "empty_snapshot"
        const val REASON_DUPLICATE_HASH = "duplicate_hash"
        const val REASON_WRITE_FAILED = "write_failed"

        private const val HEX = "0123456789abcdef"

        /** Invalid or hard-denied allowlist entries are dropped; limits are clamped to sane values. */
        private fun sanitize(c: AiAppCaptureConfig): AiAppCaptureConfig = c.copy(
            allowlist = AiAppAllowlist.parse(c.allowlist.joinToString(",")),
            debounceMs = c.debounceMs.coerceAtLeast(0L),
            maxFileBytes = c.maxFileBytes.coerceAtLeast(1L),
            maxRotatedFiles = c.maxRotatedFiles.coerceAtLeast(0),
            maxSummaryChars = c.maxSummaryChars.coerceAtLeast(1),
        )

        private val WHITESPACE = Regex("[\\s\\u00A0\\u1680\\u2000-\\u200F\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]+")

        /** View-id fragments of password / OTP / card / national-id inputs. */
        val SENSITIVE_ID_TOKENS: List<String> = listOf(
            "password", "passcode", "otp", "card_number", "cardnumber", "credit_card", "creditcard",
            "cvv", "cvc", "ssn", "resident", "auth_code", "verify_code", "verification_code", "secret_code",
        )

        /** Short labels (<= 48 chars) of OTP / payment / auth screens; longer prose is treated as content. */
        val SENSITIVE_LABEL_WORDS: List<String> = listOf(
            "password", "passcode", "one-time code", "one time code", "verification code", "security code",
            "auth code", "authentication code", "credit card", "debit card", "card number", "cvv", "cvc",
            "social security", "bank account", "routing number", "payment method", "checkout", "wire transfer",
            "two-factor", "2fa", "passkey",
            "비밀번호", "비밀 번호", "인증번호", "인증 번호", "인증코드", "인증 코드", "보안코드", "보안 코드",
            "카드번호", "카드 번호", "유효기간", "주민등록번호", "주민번호", "계좌번호", "계좌 번호",
            "송금", "이체", "결제", "간편결제", "패스워드",
        )
    }
}
