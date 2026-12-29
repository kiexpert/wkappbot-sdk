package kr.kivilab.appbot.wkweb

import java.net.URI
import java.net.URISyntaxException
import java.time.Instant

/**
 * `wkweb` Kotlin host — stage 2 of the a11y-first web/app interpretation layer: the pure-Kotlin/JVM
 * port of `experiments/wkweb/wkweb.mjs` (SPEC.md, PR #1565, tracking #1432).
 *
 * Pure Kotlin/JVM + stdlib only — zero Android types, zero org.json — so the same source compiles
 * in the app, in the `jvmhost` JVM target and in fast unit tests. Nothing here wires the app
 * runtime: the host is default-OFF and callable on its own (no UI/behaviour change).
 *
 * Philosophy (never inverted):
 *   The ONE semantic body is the canonical a11y node: { ref, role, name, state, actions, children }.
 *   "Web" (CDP Accessibility.getFullAXTree, kind="cdp") and "Android app" (AccessibilityNodeInfo,
 *   kind="android") are two BACKEND ADAPTERS projected into the SAME canonical node; the DOM
 *   fallback / synthetic input uses kind="canonical". A caller never knows which backend sits below.
 *
 * Wire contract (reuses the wk_host/1 JSONL envelope, #1551):
 *   request : {"v":1,"id":<id>,"cap":"wkweb"|"web","op":"open|find|click|fill|state","args":{...}}
 *   response: {"v":1,"id":<id>,"ok":<bool>,"result":<any>,"err":null|{"code":"ERR_...","message":"..."}}
 *
 * Five verbs, one shape:
 *   open  {url}                         -> navigate (http/https only), snapshot
 *   state {}                            -> refresh snapshot from adapter, snapshot
 *   find  {role?, name?, text?, regex?, limit?, includeHidden?, caseSensitive?} -> search snapshot
 *   click {ref}                         -> gate -> adapter.click -> snapshot (refs rotate)
 *   fill  {ref, value|vault}            -> gate -> (vault resolve) -> adapter.fill -> snapshot
 *
 * Invariants enforced here (same as the Node reference):
 *  - Harness pre-judgment: every verb is judged by the injected gate BEFORE any adapter call.
 *    A deny (or a throwing gate) leaves the adapter call counter at 0. Default DENY when no gate.
 *  - Stale refs: refs carry their snapshot generation (e<N>g<generation>). A ref from an older
 *    snapshot is refused with ERR_STALE_REF before an adapter call.
 *  - Secret boundary: password/card fields (state.sensitive) can only be filled through a vault
 *    handle. Raw plaintext values on a sensitive node are refused (ERR_SECRET_FORBIDDEN). Secret
 *    values never appear in a response, an error message, or the single audit JSONL line (0 bytes).
 *  - Dangerous schemes: open accepts http:/https: only; javascript:, file:, data:, vbscript:,
 *    about:, blob:, chrome:, ftp:, mailto:, scheme-less URLs and user:pass@ credentials are
 *    refused BEFORE the gate and the adapter are reached.
 *  - Focus theft 0: an adapter that declares stealsFocus=true or tabIsolation="shared" (the
 *    human's tab) is refused at host creation with ERR_ADAPTER.
 *  - Unknown fields (envelope, args, raw backend nodes) are IGNORED (forward-compatible). Unknown
 *    cap/op are a clean ERR_UNSUPPORTED_CAP, unknown roles project to "generic".
 *  - One audit line per frame, fixed field order, structural metadata only (no arg values, no URL
 *    query, no secret, no vault handle).
 *  - Vault-resolved secrets are masked in every later snapshot (name/value, incl. a truncated prefix) and
 *    the snapshot URL omits query/fragment/user info. open/click/fill drop the current snapshot before
 *    the adapter acts, so a failed re-snapshot leaves no snapshot and old refs cannot act twice.
 */
object WkwebHost {
    const val PROTOCOL_VERSION = 1
    const val CAP = "wkweb"
    const val CAP_ALIAS = "web"
    const val AUDIT_FORMAT = "wkweb.a11y.audit/1"

    val VERBS: List<String> = listOf("open", "find", "click", "fill", "state")
    val REQUEST_FIELDS: List<String> = listOf("v", "id", "cap", "op", "args")
    val RESPONSE_FIELDS: List<String> = listOf("v", "id", "ok", "result", "err")
    val AUDIT_FIELDS: List<String> = listOf(
        "seq", "ts", "session", "v", "id", "op", "decision", "err", "ref",
        "arg_keys", "value_bytes", "secret", "target", "bytes", "ms",
    )

    const val REDACTED = "[REDACTED]"

    /** Canonical role vocabulary (40). Any role outside this set projects to `generic`. */
    val CANONICAL_ROLES: List<String> = listOf(
        "document", "generic", "group", "banner", "navigation", "main", "form", "region",
        "article", "complementary", "contentinfo", "paragraph", "heading", "statictext",
        "button", "link", "textbox", "searchbox", "checkbox", "radio", "switch",
        "combobox", "listbox", "option", "menuitem", "tab", "spinbutton",
        "img", "list", "listitem", "table", "row", "cell", "dialog", "alert", "status",
        "progressbar", "slider", "separator", "toolbar",
    )

    val CLICK_ROLES: Set<String> = setOf(
        "button", "link", "checkbox", "radio", "switch", "combobox", "option", "menuitem", "tab",
    )
    val FILL_ROLES: Set<String> = setOf("textbox", "searchbox", "spinbutton")
    val ACTION_VOCAB: List<String> = listOf("click", "fill")

    val STATE_FIELDS: List<String> = listOf(
        "disabled", "hidden", "focused", "editable", "readonly", "required",
        "checked", "selected", "expanded", "sensitive", "value",
    )

    const val ERR_PARSE = "ERR_PARSE"
    const val ERR_FRAME = "ERR_FRAME"
    const val ERR_VERSION = "ERR_VERSION"
    const val ERR_UNSUPPORTED_CAP = "ERR_UNSUPPORTED_CAP"
    const val ERR_ARGS = "ERR_ARGS"
    const val ERR_URL_SCHEME = "ERR_URL_SCHEME"
    const val ERR_URL_CREDENTIALS = "ERR_URL_CREDENTIALS"
    const val ERR_NO_SNAPSHOT = "ERR_NO_SNAPSHOT"
    const val ERR_UNKNOWN_REF = "ERR_UNKNOWN_REF"
    const val ERR_STALE_REF = "ERR_STALE_REF"
    const val ERR_ACTION_NOT_ALLOWED = "ERR_ACTION_NOT_ALLOWED"
    const val ERR_SECRET_FORBIDDEN = "ERR_SECRET_FORBIDDEN"
    const val ERR_VAULT_UNAVAILABLE = "ERR_VAULT_UNAVAILABLE"
    const val ERR_GATE_DENIED = "ERR_GATE_DENIED"
    const val ERR_ADAPTER = "ERR_ADAPTER"
    const val ERR_LIMIT = "ERR_LIMIT"
    const val ERR_INTERNAL = "ERR_INTERNAL"

    val ERROR_CODES: List<String> = listOf(
        ERR_PARSE, ERR_FRAME, ERR_VERSION, ERR_UNSUPPORTED_CAP, ERR_ARGS, ERR_URL_SCHEME,
        ERR_URL_CREDENTIALS, ERR_NO_SNAPSHOT, ERR_UNKNOWN_REF, ERR_STALE_REF, ERR_ACTION_NOT_ALLOWED,
        ERR_SECRET_FORBIDDEN, ERR_VAULT_UNAVAILABLE, ERR_GATE_DENIED, ERR_ADAPTER, ERR_LIMIT, ERR_INTERNAL,
    )

    const val MAX_URL_BYTES = 4096
    const val MAX_VALUE_BYTES = 8192
    const val MAX_NAME_CHARS = 512
    const val MAX_VALUE_CHARS = 4096
    const val MAX_REGEX_CHARS = 256
    /** A find regex backtracks on the platform engine, which cannot be stopped: the pattern and its input are bounded instead. */
    private const val MAX_REGEX_QUANTIFIERS = 2
    private const val MAX_REGEX_BRANCHES = 8
    private const val MAX_REGEX_INPUT = 512
    private val GROUP_OPENERS = listOf(":", "=", "!", "i)", "i:")

    /** False for a pattern whose match time could explode: a repeated group, a back-reference, or too many choices. */
    internal fun boundedRegex(src: String): Boolean {
        var quantifiers = 0
        var branches = 0
        var inClass = 0
        var i = 0
        while (i < src.length) {
            val c = src[i]
            if (c == '\\') {
                val next = src.getOrNull(i + 1) ?: return true // the engine refuses it
                if (next in '1'..'9' || next == 'k' || next == 'Q') return false
                i += 2
                continue
            }
            if (inClass > 0) {
                if (c == '[') inClass++ else if (c == ']') inClass--
            } else when (c) {
                '[' -> inClass++
                '|' -> branches++
                // a closed list after "(?": other flags (x hides a quantifier behind a space), names and lookbehind are refused
                '(' -> if (src.getOrNull(i + 1) == '?') {
                    if (GROUP_OPENERS.none { src.startsWith(it, i + 2) }) return false
                    i++ // this '?' is not a quantifier
                }
                ')' -> if (src.getOrNull(i + 1)?.let { it == '*' || it == '+' || it == '?' || it == '{' } == true) return false
                '*', '+', '?', '{' -> {
                    quantifiers++
                    if (c == '{') i = src.indexOf('}', i).let { if (it < 0) src.length else it }
                    if (src.getOrNull(i + 1).let { it == '?' || it == '+' }) i++ // lazy or possessive mark
                }
            }
            i++
        }
        return quantifiers <= MAX_REGEX_QUANTIFIERS && branches <= MAX_REGEX_BRANCHES
    }
    const val DEFAULT_MAX_NODES = 500
    const val DEFAULT_FIND_LIMIT = 50
    const val MAX_FIND_LIMIT = 200

    private const val MAX_JSON_DEPTH = 64
    private const val MAX_PARSED_JSON_CHARS = 4_000_000

    private val NAME_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,47}$")
    private val REF_RE = Regex("^e([1-9][0-9]{0,5})g([1-9][0-9]{0,5})$")
    private val VAULT_HANDLE_RE = Regex("^[A-Za-z0-9._:-]{1,64}$")
    private val SCHEME_RE = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
    private val GATE_CODE_RE = Regex("^ERR_[A-Z0-9_]{1,48}$")
    private val CONTROL_RE = Regex("[\\u0000-\\u001f\\u007f]")
    private val ROLE_KEY_RE = Regex("[\\s_-]+")

    private val ROLE_ALIASES: Map<String, String> = mapOf(
        "document" to "document", "rootwebarea" to "document", "webarea" to "document", "application" to "document",
        "generic" to "generic", "none" to "generic", "presentation" to "generic", "group" to "group",
        "banner" to "banner", "navigation" to "navigation", "main" to "main", "form" to "form",
        "region" to "region", "article" to "article", "complementary" to "complementary",
        "contentinfo" to "contentinfo", "paragraph" to "paragraph", "heading" to "heading",
        "statictext" to "statictext", "text" to "statictext", "textnode" to "statictext",
        "button" to "button", "pushbutton" to "button", "togglebutton" to "button",
        "link" to "link",
        "textbox" to "textbox", "textfield" to "textbox", "textarea" to "textbox",
        "searchbox" to "searchbox", "searchfield" to "searchbox",
        "checkbox" to "checkbox", "radio" to "radio", "radiobutton" to "radio", "switch" to "switch",
        "combobox" to "combobox", "popupbutton" to "combobox",
        "listbox" to "listbox", "option" to "option", "menuitem" to "menuitem", "tab" to "tab",
        "spinbutton" to "spinbutton",
        "img" to "img", "image" to "img", "list" to "list", "listitem" to "listitem",
        "table" to "table", "grid" to "table", "row" to "row", "cell" to "cell", "gridcell" to "cell",
        "columnheader" to "cell", "rowheader" to "cell",
        "dialog" to "dialog", "alertdialog" to "dialog", "alert" to "alert",
        "status" to "status", "log" to "status", "timer" to "status", "marquee" to "status",
        "progressbar" to "progressbar", "slider" to "slider", "separator" to "separator",
        "toolbar" to "toolbar",
    )

    private val ANDROID_CLASS_ROLES: Map<String, String> = mapOf(
        "Button" to "button", "ImageButton" to "button", "MaterialButton" to "button",
        "EditText" to "textbox", "AppCompatEditText" to "textbox", "TextInputEditText" to "textbox",
        "TextView" to "statictext", "AppCompatTextView" to "statictext", "MaterialTextView" to "statictext",
        "CheckBox" to "checkbox", "MaterialCheckBox" to "checkbox",
        "RadioButton" to "radio", "MaterialRadioButton" to "radio",
        "Switch" to "switch", "SwitchCompat" to "switch", "SwitchMaterial" to "switch", "ToggleButton" to "switch",
        "ImageView" to "img", "AppCompatImageView" to "img", "Image" to "img",
        "SeekBar" to "slider", "ProgressBar" to "progressbar", "Spinner" to "combobox",
        "AutoCompleteTextView" to "combobox", "MultiAutoCompleteTextView" to "combobox",
        "ListView" to "list", "RecyclerView" to "list", "GridView" to "list",
        "WebView" to "document",
    )

    // ---------------------------------------------------------------------------------------
    // Minimal strict JSON value tree (no org.json). Key order is insertion order, so every
    // wire object below is serialized with a fixed key order exactly like JSON.stringify.
    // ---------------------------------------------------------------------------------------

    sealed class Json {
        object Null : Json()
        data class Bool(val value: Boolean) : Json()
        /** [whole] is non-null when the number is an integer value representable as Long (JS `Number.isInteger`). */
        data class Num(val value: Double, val whole: Long?) : Json()
        data class Str(val value: String) : Json()
        data class Arr(val items: List<Json>) : Json()
        data class Obj(val fields: LinkedHashMap<String, Json>) : Json()
    }

    private fun obj(vararg pairs: Pair<String, Json>): Json.Obj {
        val fields = LinkedHashMap<String, Json>(pairs.size)
        for ((k, v) in pairs) fields[k] = v
        return Json.Obj(fields)
    }

    private fun strOrNull(s: String?): Json = if (s == null) Json.Null else Json.Str(s)
    private fun num(n: Long): Json.Num = Json.Num(n.toDouble(), n)
    private fun num(n: Int): Json.Num = num(n.toLong())
    private fun boolOf(v: Json?): Boolean = v == Json.Bool(true) || v == Json.Str("true")
    private fun utf8(s: String): Int = s.toByteArray(Charsets.UTF_8).size

    /** Parse strict JSON text. Returns null on invalid JSON, trailing junk, bad depth or oversize input. */
    fun parseJson(text: String): Json? {
        if (text.length > MAX_PARSED_JSON_CHARS) return null
        return JsonParser(text).parse()
    }

    /** Canonical JSON text of a value (no whitespace; insertion key order preserved). */
    fun stringify(value: Json): String {
        val sb = StringBuilder()
        writeJson(value, sb)
        return sb.toString()
    }

    private fun writeJson(value: Json, sb: StringBuilder) {
        when (value) {
            Json.Null -> sb.append("null")
            is Json.Bool -> sb.append(if (value.value) "true" else "false")
            is Json.Num -> sb.append(numText(value))
            is Json.Str -> writeJsonString(value.value, sb)
            is Json.Arr -> {
                sb.append('[')
                for ((idx, item) in value.items.withIndex()) {
                    if (idx > 0) sb.append(',')
                    writeJson(item, sb)
                }
                sb.append(']')
            }
            is Json.Obj -> {
                sb.append('{')
                var first = true
                for ((k, v) in value.fields) {
                    if (!first) sb.append(',')
                    first = false
                    writeJsonString(k, sb)
                    sb.append(':')
                    writeJson(v, sb)
                }
                sb.append('}')
            }
        }
    }

    private fun numText(n: Json.Num): String {
        val whole = n.whole
        if (whole != null) return whole.toString()
        val d = n.value
        if (d.isNaN() || d.isInfinite()) return "null"
        if (d == Math.floor(d) && Math.abs(d) < 1e15) return d.toLong().toString()
        return d.toString()
    }

    private fun writeJsonString(s: String, sb: StringBuilder) {
        sb.append('"')
        for (ch in s) {
            when {
                ch == '"' -> sb.append("\\\"")
                ch == '\\' -> sb.append("\\\\")
                ch == '\b' -> sb.append("\\b")
                ch == '\u000C' -> sb.append("\\f")
                ch == '\n' -> sb.append("\\n")
                ch == '\r' -> sb.append("\\r")
                ch == '\t' -> sb.append("\\t")
                ch.code < 0x20 -> sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                else -> sb.append(ch)
            }
        }
        sb.append('"')
    }

    private class JsonParser(private val s: String) {
        private var i = 0

        fun parse(): Json? = try {
            skipWs()
            val v = readValue(0)
            skipWs()
            if (i != s.length) null else v
        } catch (_: JsonFail) {
            null
        }

        private class JsonFail : RuntimeException()

        private fun fail(): Nothing = throw JsonFail()

        private fun skipWs() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
        }

        private fun readValue(depth: Int): Json {
            if (depth > MAX_JSON_DEPTH || i >= s.length) fail()
            return when (s[i]) {
                '{' -> readObject(depth + 1)
                '[' -> readArray(depth + 1)
                '"' -> Json.Str(readString())
                't' -> { expect("true"); Json.Bool(true) }
                'f' -> { expect("false"); Json.Bool(false) }
                'n' -> { expect("null"); Json.Null }
                else -> if (s[i] == '-' || s[i] in '0'..'9') readNumber() else fail()
            }
        }

        private fun expect(word: String) {
            if (i + word.length > s.length || !s.regionMatches(i, word, 0, word.length)) fail()
            i += word.length
        }

        private fun readObject(depth: Int): Json.Obj {
            i++ // '{'
            val fields = LinkedHashMap<String, Json>()
            skipWs()
            if (i < s.length && s[i] == '}') { i++; return Json.Obj(fields) }
            while (true) {
                skipWs()
                if (i >= s.length || s[i] != '"') fail()
                val key = readString()
                skipWs()
                if (i >= s.length || s[i] != ':') fail()
                i++
                skipWs()
                fields[key] = readValue(depth)
                skipWs()
                if (i >= s.length) fail()
                when (s[i]) {
                    ',' -> i++
                    '}' -> { i++; return Json.Obj(fields) }
                    else -> fail()
                }
            }
        }

        private fun readArray(depth: Int): Json.Arr {
            i++ // '['
            val items = ArrayList<Json>()
            skipWs()
            if (i < s.length && s[i] == ']') { i++; return Json.Arr(items) }
            while (true) {
                skipWs()
                items.add(readValue(depth))
                skipWs()
                if (i >= s.length) fail()
                when (s[i]) {
                    ',' -> i++
                    ']' -> { i++; return Json.Arr(items) }
                    else -> fail()
                }
            }
        }

        private fun readString(): String {
            i++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) fail()
                val ch = s[i++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (i >= s.length) fail()
                        when (val esc = s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) fail()
                                val hex = s.substring(i, i + 4)
                                val code = hex.toIntOrNull(16) ?: fail()
                                sb.append(code.toChar())
                                i += 4
                            }
                            else -> fail()
                        }
                    }
                    ch.code < 0x20 -> fail()
                    else -> sb.append(ch)
                }
            }
        }

        private fun readNumber(): Json.Num {
            val start = i
            if (i < s.length && s[i] == '-') i++
            if (i >= s.length) fail()
            if (s[i] == '0') {
                i++
            } else if (s[i] in '1'..'9') {
                i++
                while (i < s.length && s[i] in '0'..'9') i++
            } else fail()
            var hasFractionOrExponent = false
            if (i < s.length && s[i] == '.') {
                hasFractionOrExponent = true
                i++
                if (i >= s.length || s[i] !in '0'..'9') fail()
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                hasFractionOrExponent = true
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                if (i >= s.length || s[i] !in '0'..'9') fail()
                while (i < s.length && s[i] in '0'..'9') i++
            }
            val literal = s.substring(start, i)
            if (!hasFractionOrExponent) {
                val whole = literal.toLongOrNull()
                if (whole != null) return Json.Num(whole.toDouble(), whole)
                val d = literal.toDoubleOrNull() ?: fail()
                return Json.Num(d, null)
            }
            val d = literal.toDoubleOrNull() ?: fail()
            val whole = if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) <= 9.007199254740992E15) d.toLong() else null
            return Json.Num(d, whole)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Canonical a11y node + state.
    // ---------------------------------------------------------------------------------------

    data class A11yState(
        val disabled: Boolean = false,
        val hidden: Boolean = false,
        val focused: Boolean = false,
        val editable: Boolean = false,
        val readonly: Boolean = false,
        val required: Boolean = false,
        val checked: Json = Json.Null,
        val selected: Boolean = false,
        val expanded: Json = Json.Null,
        val sensitive: Boolean = false,
        val value: String? = null,
    ) {
        /** Fixed key order: disabled, hidden, focused, editable, readonly, required, checked, selected, expanded, sensitive, value. */
        fun toJson(): Json.Obj = obj(
            "disabled" to Json.Bool(disabled),
            "hidden" to Json.Bool(hidden),
            "focused" to Json.Bool(focused),
            "editable" to Json.Bool(editable),
            "readonly" to Json.Bool(readonly),
            "required" to Json.Bool(required),
            "checked" to checked,
            "selected" to Json.Bool(selected),
            "expanded" to expanded,
            "sensitive" to Json.Bool(sensitive),
            "value" to strOrNull(value),
        )
    }

    data class A11yNode(
        val ref: String? = null,
        val role: String,
        val name: String,
        val state: A11yState,
        val actions: List<String>,
        val children: List<A11yNode> = emptyList(),
    ) {
        /** Fixed key order: ref, role, name, state, actions, children. */
        fun toJson(): Json.Obj = obj(
            "ref" to strOrNull(ref),
            "role" to Json.Str(role),
            "name" to Json.Str(name),
            "state" to state.toJson(),
            "actions" to Json.Arr(actions.map { Json.Str(it) }),
            "children" to Json.Arr(children.map { it.toJson() }),
        )

        fun flat(depth: Int = 0): FlatNode = FlatNode(ref, role, name, state, actions, depth)
    }

    /** A snapshot node: the canonical 5 fields plus its DFS depth. */
    data class FlatNode(
        val ref: String?,
        val role: String,
        val name: String,
        val state: A11yState,
        val actions: List<String>,
        val depth: Int = 0,
    ) {
        /** Five public fields: ref, role, name, state, actions. */
        fun toPublicJson(): Json.Obj = obj(
            "ref" to strOrNull(ref),
            "role" to Json.Str(role),
            "name" to Json.Str(name),
            "state" to state.toJson(),
            "actions" to Json.Arr(actions.map { Json.Str(it) }),
        )

        /** Snapshot node: the five public fields plus depth. */
        fun toSnapshotJson(): Json.Obj {
            val m = LinkedHashMap<String, Json>(6)
            m["ref"] = strOrNull(ref)
            m["role"] = Json.Str(role)
            m["name"] = Json.Str(name)
            m["state"] = state.toJson()
            m["actions"] = Json.Arr(actions.map { Json.Str(it) })
            m["depth"] = num(depth)
            return Json.Obj(m)
        }
    }

    /** Any role name (raw CDP/Android/alias or canonical) to the canonical vocabulary. */
    fun canonicalRole(rawRole: Json?): String = if (rawRole is Json.Str) canonicalRole(rawRole.value) else "generic"

    private fun canonicalRole(rawRole: String?): String {
        if (rawRole == null) return "generic"
        val key = rawRole.trim().lowercase().replace(ROLE_KEY_RE, "")
        if (key.isEmpty()) return "generic"
        return ROLE_ALIASES[key] ?: "generic"
    }

    private fun cleanName(v: Json?): String = if (v is Json.Str) cleanName(v.value) else ""
    private fun cleanName(s: String?): String = s?.trim()?.take(MAX_NAME_CHARS) ?: ""

    private fun normalizeChecked(v: Json?): Json = when {
        v == Json.Bool(true) || v == Json.Str("true") -> Json.Bool(true)
        v == Json.Bool(false) || v == Json.Str("false") -> Json.Bool(false)
        v == Json.Str("mixed") -> Json.Str("mixed")
        else -> Json.Null
    }

    private fun normalizeExpanded(v: Json?): Json = when {
        v == Json.Bool(true) || v == Json.Str("true") -> Json.Bool(true)
        v == Json.Bool(false) || v == Json.Str("false") -> Json.Bool(false)
        else -> Json.Null
    }

    private fun deriveActions(role: String, state: A11yState): List<String> {
        val actions = ArrayList<String>(2)
        if (state.hidden) return actions
        if (role in CLICK_ROLES && !state.disabled) actions.add("click")
        if (state.editable) actions.add("fill")
        return actions
    }

    /** Normalize a raw canonical node (unknown fields ignored, actions can only be restricted). */
    fun normalizeA11yNode(raw: Json, ref: String? = null): A11yNode {
        val r = raw as? Json.Obj ?: obj()
        val role = canonicalRole(r.fields["role"])
        val name = cleanName(r.fields["name"])
        val rs = r.fields["state"] as? Json.Obj ?: obj()

        val disabled = boolOf(rs.fields["disabled"])
        val hidden = boolOf(rs.fields["hidden"])
        val focused = boolOf(rs.fields["focused"])
        val readonly = boolOf(rs.fields["readonly"])
        val required = boolOf(rs.fields["required"])
        val selected = boolOf(rs.fields["selected"])
        val sensitive = boolOf(rs.fields["sensitive"])
        val checked = normalizeChecked(rs.fields["checked"])
        val expanded = normalizeExpanded(rs.fields["expanded"])
        val editable = role in FILL_ROLES && !readonly && !disabled && !hidden

        var value: String? = if (rs.fields.containsKey("value")) {
            (rs.fields["value"] as? Json.Str)?.value
        } else {
            (r.fields["value"] as? Json.Str)?.value
        }
        if (value == "") value = null
        if (value != null) value = value.take(MAX_VALUE_CHARS)
        if (sensitive) value = if (value == null) null else REDACTED

        val state = A11yState(
            disabled = disabled,
            hidden = hidden,
            focused = focused,
            editable = editable,
            readonly = readonly,
            required = required,
            checked = checked,
            selected = selected,
            expanded = expanded,
            sensitive = sensitive,
            value = value,
        )

        var actions = deriveActions(role, state)
        val providedActions = r.fields["actions"]
        if (providedActions is Json.Arr) {
            val provided = providedActions.items.filterIsInstance<Json.Str>().map { it.value.lowercase() }.toSet()
            actions = actions.filter { it in provided }
        }

        val children = (r.fields["children"] as? Json.Arr)?.items?.map { normalizeA11yNode(it) } ?: emptyList()

        val refVal = r.fields["ref"]
        val resolvedRef = when {
            refVal is Json.Str && refVal.value.isNotEmpty() -> refVal.value
            !ref.isNullOrEmpty() -> ref
            else -> null
        }
        return A11yNode(resolvedRef, role, name, state, actions, children)
    }

    private fun axValue(v: Json?): String = when (v) {
        is Json.Str -> v.value
        is Json.Obj -> when (val inner = v.fields["value"]) {
            is Json.Str -> inner.value
            is Json.Num -> numText(inner)
            is Json.Bool -> if (inner.value) "true" else "false"
            else -> ""
        }
        else -> ""
    }

    private fun axProperties(node: Json.Obj): Map<String, Json> {
        val out = LinkedHashMap<String, Json>()
        when (val props = node.fields["properties"]) {
            is Json.Arr -> {
                for (p in props.items) {
                    if (p !is Json.Obj) continue
                    val pname = (p.fields["name"] as? Json.Str)?.value ?: continue
                    val pv = p.fields["value"] ?: Json.Null
                    out[pname] = if (pv is Json.Obj) (pv.fields["value"] ?: Json.Null) else pv
                }
            }
            is Json.Obj -> out.putAll(props.fields)
            else -> {}
        }
        return out
    }

    /**
     * Project one Chrome DevTools Protocol `Accessibility.getFullAXTree` node into the canonical
     * a11y node. Returns null for an ignored node (the tree builder lifts its children into place).
     */
    fun projectCdpAxNode(cdpNode: Json, ref: String? = null): A11yNode? {
        val n = cdpNode as? Json.Obj ?: return null
        if (n.fields["ignored"] == Json.Bool(true)) return null

        val role = canonicalRole(axValue(n.fields["role"]))
        val name = axValue(n.fields["name"]).ifEmpty { (n.fields["name"] as? Json.Str)?.value ?: "" }
        val props = axProperties(n)
        val value = axValue(n.fields["value"])

        val sensitive = props["protected"] == Json.Bool(true) || props["sensitive"] == Json.Bool(true) ||
            props["password"] == Json.Bool(true) || n.fields["sensitive"] == Json.Bool(true) ||
            (n.fields["inputType"] as? Json.Str)?.value == "password"

        val checkedRaw = if (props.containsKey("checked")) props["checked"] else n.fields["checked"]
        val expandedRaw = if (props.containsKey("expanded")) props["expanded"] else n.fields["expanded"]

        val state = obj(
            "disabled" to Json.Bool(boolOf(props["disabled"]) || n.fields["disabled"] == Json.Bool(true)),
            "hidden" to Json.Bool(boolOf(props["hidden"]) || n.fields["hidden"] == Json.Bool(true)),
            "focused" to Json.Bool(boolOf(props["focused"]) || n.fields["focused"] == Json.Bool(true)),
            "readonly" to Json.Bool(boolOf(props["readonly"]) || n.fields["readonly"] == Json.Bool(true)),
            "required" to Json.Bool(boolOf(props["required"]) || n.fields["required"] == Json.Bool(true)),
            "checked" to normalizeChecked(checkedRaw),
            "selected" to Json.Bool(boolOf(props["selected"]) || n.fields["selected"] == Json.Bool(true)),
            "expanded" to normalizeExpanded(expandedRaw),
            "sensitive" to Json.Bool(sensitive),
            "value" to strOrNull(value.ifEmpty { null }),
        )

        val raw = obj(
            "ref" to (n.fields["ref"] ?: Json.Null),
            "role" to Json.Str(role),
            "name" to Json.Str(name),
            "state" to state,
            "value" to strOrNull(value.ifEmpty { null }),
        )
        return normalizeA11yNode(raw, ref)
    }

    /**
     * Project one Android `AccessibilityNodeInfo` (JSON model, nested children) into the canonical
     * a11y node. Returns null when `isImportantForAccessibility` is false.
     */
    fun projectAndroidNode(androidNode: Json, ref: String? = null): A11yNode? {
        val n = androidNode as? Json.Obj ?: return null
        if (n.fields["isImportantForAccessibility"] == Json.Bool(false)) return null

        val className = (n.fields["className"] as? Json.Str)?.value ?: ""
        val shortClass = className.split('.').lastOrNull() ?: ""

        var role = ANDROID_CLASS_ROLES[shortClass] ?: "generic"
        if (n.fields["isHeading"] == Json.Bool(true)) role = "heading"
        // A clickable TextView is Android's usual "link" (clickable text), matching CDP role "link".
        if (role == "statictext" && n.fields["isClickable"] == Json.Bool(true)) role = "link"

        val contentDescription = cleanName(n.fields["contentDescription"])
        val text = (n.fields["text"] as? Json.Str)?.value ?: ""
        val hintJson: Json? = if (n.fields["hintText"] is Json.Str) n.fields["hintText"] else if (n.fields["hint"] is Json.Str) n.fields["hint"] else null

        val isTextEntry = role in FILL_ROLES || role == "combobox"
        val name = if (isTextEntry) {
            contentDescription.ifEmpty { cleanName(hintJson) }
        } else {
            contentDescription.ifEmpty { cleanName(text) }.ifEmpty { cleanName(hintJson) }
        }
        val value: String? = if (isTextEntry) text.ifEmpty { null } else null

        val sensitive = n.fields["isPassword"] == Json.Bool(true) || n.fields["sensitive"] == Json.Bool(true) ||
            (n.fields["inputType"] as? Json.Str)?.value == "password"

        val readonly = n.fields["isReadOnly"] == Json.Bool(true) || n.fields["readonly"] == Json.Bool(true) ||
            (isTextEntry && n.fields["isEditable"] == Json.Bool(false) && n.fields["isEnabled"] != Json.Bool(false))

        val checked: Json = if (n.fields["isCheckable"] == Json.Bool(true) || role == "checkbox" || role == "radio" || role == "switch") {
            Json.Bool(n.fields["isChecked"] == Json.Bool(true))
        } else {
            Json.Null
        }

        val state = obj(
            "disabled" to Json.Bool(n.fields["isEnabled"] == Json.Bool(false)),
            "hidden" to Json.Bool(n.fields["isVisibleToUser"] == Json.Bool(false) || n.fields["visibleToUser"] == Json.Bool(false)),
            "focused" to Json.Bool(n.fields["isFocused"] == Json.Bool(true)),
            "readonly" to Json.Bool(readonly),
            "required" to Json.Bool(n.fields["isRequired"] == Json.Bool(true)),
            "checked" to checked,
            "selected" to Json.Bool(n.fields["isSelected"] == Json.Bool(true)),
            "expanded" to (n.fields["isExpanded"] as? Json.Bool ?: Json.Null),
            "sensitive" to Json.Bool(sensitive),
            "value" to strOrNull(value),
        )

        val children = (n.fields["children"] as? Json.Arr)?.items?.mapNotNull { projectAndroidNode(it) } ?: emptyList()

        val raw = obj(
            "ref" to (n.fields["ref"] ?: Json.Null),
            "role" to Json.Str(role),
            "name" to Json.Str(name),
            "state" to state,
            "value" to strOrNull(value),
        )
        return normalizeA11yNode(raw, ref).copy(children = children)
    }

    // ---------------------------------------------------------------------------------------
    // Tree projection + ref assignment.
    // Refs embed the snapshot generation: e<preorder index>g<generation>.
    // ---------------------------------------------------------------------------------------

    data class Projected(
        val roots: List<A11yNode>,
        val flat: List<FlatNode>,
        val byRef: Map<String, FlatNode>,
        val truncated: Boolean,
    )

    private class TreeBuilder(private val generation: Int, private val maxNodes: Int) {
        val flat = ArrayList<FlatNode>()
        val byRef = LinkedHashMap<String, FlatNode>()
        var truncated = false
        private var counter = 0

        fun build(node: A11yNode, depth: Int): A11yNode? {
            if (counter >= maxNodes) {
                truncated = true
                return null
            }
            counter += 1
            val ref = "e${counter}g$generation"
            val flatNode = FlatNode(ref, node.role, node.name, node.state, node.actions, depth)
            byRef[ref] = flatNode
            flat.add(flatNode)
            val outChildren = ArrayList<A11yNode>()
            for (child in node.children) {
                val built = build(child, depth + 1) ?: continue
                outChildren.add(built)
            }
            return A11yNode(ref, node.role, node.name, node.state, node.actions, outChildren)
        }
    }

    private fun finalizeTree(canonRoots: List<A11yNode>, generation: Int, maxNodes: Int): Projected {
        val builder = TreeBuilder(generation, maxNodes)
        val roots = ArrayList<A11yNode>()
        for (r in canonRoots) {
            val built = builder.build(r, 0) ?: continue
            roots.add(built)
        }
        return Projected(roots, builder.flat, builder.byRef, builder.truncated)
    }

    private fun nodeKey(v: Json?): String? = when (v) {
        null, Json.Null -> null
        is Json.Str -> v.value
        is Json.Num -> v.whole?.toString() ?: numText(v)
        is Json.Bool -> if (v.value) "true" else "false"
        else -> null
    }

    /** Project a flat CDP AX tree (`nodeId`/`parentId`/`childIds`) into canonical nodes with refs. */
    fun projectCdpAxTree(nodes: Json, generation: Int = 1, maxNodes: Int = DEFAULT_MAX_NODES): Projected {
        val gen = if (generation > 0) generation else 1
        val cap = if (maxNodes > 0) maxNodes else DEFAULT_MAX_NODES
        if (nodes !is Json.Arr) return finalizeTree(emptyList(), gen, cap)

        val list = nodes.items.filterIsInstance<Json.Obj>()
        val byId = HashMap<String, Json.Obj>()
        val referencedAsChild = HashSet<String>()
        for (n in list) {
            nodeKey(n.fields["nodeId"])?.let { byId[it] = n }
            val childIds = n.fields["childIds"]
            if (childIds is Json.Arr) {
                for (cid in childIds.items) nodeKey(cid)?.let { referencedAsChild.add(it) }
            }
        }
        val visited = HashSet<String>()

        fun build(raw: Json.Obj): List<A11yNode> {
            val key = nodeKey(raw.fields["nodeId"])
            if (key != null && !visited.add(key)) return emptyList()

            val kidsRaw = ArrayList<Json.Obj>()
            val childIds = raw.fields["childIds"]
            if (childIds is Json.Arr) {
                for (cid in childIds.items) nodeKey(cid)?.let { k -> byId[k]?.let { kidsRaw.add(it) } }
            }

            if (raw.fields["ignored"] == Json.Bool(true)) {
                val lifted = ArrayList<A11yNode>()
                for (c in kidsRaw) lifted.addAll(build(c))
                return lifted
            }
            val projected = projectCdpAxNode(raw)
            if (projected == null) {
                val lifted = ArrayList<A11yNode>()
                for (c in kidsRaw) lifted.addAll(build(c))
                return lifted
            }
            val children = ArrayList<A11yNode>()
            for (c in kidsRaw) children.addAll(build(c))
            return listOf(projected.copy(children = children))
        }

        val roots = ArrayList<A11yNode>()
        for (n in list) {
            val pid = nodeKey(n.fields["parentId"])
            val hasParent = pid != null && byId.containsKey(pid)
            val idKey = nodeKey(n.fields["nodeId"])
            val isChild = idKey != null && referencedAsChild.contains(idKey)
            // A node listed in someone's childIds is never a root, even when parentId is omitted.
            if (!hasParent && !isChild) roots.addAll(build(n))
        }
        if (roots.isEmpty()) {
            for (n in list) {
                val built = build(n)
                if (built.isNotEmpty()) {
                    roots.addAll(built)
                    break
                }
            }
        }
        return finalizeTree(roots, gen, cap)
    }

    /** Project an Android node tree (nested `children`) into canonical nodes with refs. */
    fun projectAndroidTree(roots: Json, generation: Int = 1, maxNodes: Int = DEFAULT_MAX_NODES): Projected {
        val gen = if (generation > 0) generation else 1
        val cap = if (maxNodes > 0) maxNodes else DEFAULT_MAX_NODES
        val list: List<Json> = when (roots) {
            is Json.Arr -> roots.items
            Json.Null -> emptyList()
            else -> listOf(roots)
        }
        val canon = list.mapNotNull { projectAndroidNode(it) }
        return finalizeTree(canon, gen, cap)
    }

    /** Project already-canonical nodes (DOM fallback / synthetic input) with refs. */
    fun projectCanonicalTree(roots: Json, generation: Int = 1, maxNodes: Int = DEFAULT_MAX_NODES): Projected {
        val gen = if (generation > 0) generation else 1
        val cap = if (maxNodes > 0) maxNodes else DEFAULT_MAX_NODES
        val list: List<Json> = when (roots) {
            is Json.Arr -> roots.items
            Json.Null -> emptyList()
            else -> listOf(roots)
        }
        val canon = list.map { normalizeA11yNode(it) }
        return finalizeTree(canon, gen, cap)
    }

    // ---------------------------------------------------------------------------------------
    // Adapter contract + host.
    // ---------------------------------------------------------------------------------------

    /** Frozen per-call adapter context: the adapter knows nothing else of the session. */
    data class AdapterContext(val session: String, val op: String, val generation: Int)

    /** Raw adapter snapshot: `{url, title, nodes}` where `nodes` is the raw backend node array/tree. */
    data class RawSnapshot(
        val url: String? = null,
        val title: String? = null,
        val nodes: Json = Json.Arr(emptyList()),
    )

    class WkwebException(val code: String, override val message: String, val extra: Json.Obj? = null) : RuntimeException(message) {
        fun toErrJson(): Json.Obj {
            val m = LinkedHashMap<String, Json>()
            m["code"] = Json.Str(code)
            m["message"] = Json.Str(message)
            extra?.fields?.forEach { (k, v) -> m[k] = v }
            return Json.Obj(m)
        }
    }

    private fun wkErr(code: String, message: String, extra: Json.Obj? = null): WkwebException {
        val normalized = if (code in ERROR_CODES || GATE_CODE_RE.matches(code)) code else ERR_INTERNAL
        return WkwebException(normalized, message, extra)
    }

    /**
     * Backend adapter. `kind` is `"cdp"` (flat AXNode[]), `"android"` (nested AccessibilityNodeInfo)
     * or `"canonical"` (already canonical). An adapter must be a DEDICATED AI surface: declaring
     * [stealsFocus] or [tabIsolation] = "shared" is refused at host creation (§5.4).
     */
    class Adapter(
        val kind: String,
        val open: ((String, AdapterContext) -> Unit)? = null,
        val snapshot: ((AdapterContext) -> RawSnapshot?)? = null,
        val click: ((FlatNode, AdapterContext) -> Unit)? = null,
        val fill: ((FlatNode, String, AdapterContext) -> Unit)? = null,
        val stealsFocus: Boolean = false,
        val tabIsolation: String = "dedicated",
    )

    /** Validates the adapter contract; returns the violations in a fixed order (empty = valid). */
    fun validateAdapterContract(adapter: Adapter?): List<String> {
        if (adapter == null) return listOf("adapter_not_object")
        val errors = ArrayList<String>(5)
        if (adapter.kind != "cdp" && adapter.kind != "android" && adapter.kind != "canonical") errors.add("kind_invalid")
        if (adapter.snapshot == null) errors.add("snapshot_missing")
        if (adapter.open == null) errors.add("open_missing")
        if (adapter.stealsFocus) errors.add("focus_steal_declared")
        if (adapter.tabIsolation == "shared") errors.add("human_tab_shared")
        return errors
    }

    /** Vault handle resolver: returns the secret string for a handle, or null when unavailable. */
    fun interface Vault {
        fun resolve(handle: String): String?
    }

    /** One audit record — structural metadata only (never an arg value, URL query, secret or handle). */
    data class AuditEntry(
        val seq: Int,
        val ts: String,
        val session: String,
        val v: Long?,
        val id: Json,
        val op: String?,
        val decision: String,
        val err: String?,
        val ref: String?,
        val argKeys: List<String>,
        val valueBytes: Int?,
        val secret: Boolean,
        val target: String?,
        val bytes: Int,
        val ms: Double,
    ) {
        /** Fixed key order: seq, ts, session, v, id, op, decision, err, ref, arg_keys, value_bytes, secret, target, bytes, ms. */
        fun toJson(): Json.Obj = obj(
            "seq" to num(seq),
            "ts" to Json.Str(ts),
            "session" to Json.Str(session),
            "v" to (v?.let { num(it) } ?: Json.Null),
            "id" to id,
            "op" to strOrNull(op),
            "decision" to Json.Str(decision),
            "err" to strOrNull(err),
            "ref" to strOrNull(ref),
            "arg_keys" to Json.Arr(argKeys.map { Json.Str(it) }),
            "value_bytes" to (valueBytes?.let { num(it) } ?: Json.Null),
            "secret" to Json.Bool(secret),
            "target" to strOrNull(target),
            "bytes" to num(bytes),
            "ms" to Json.Num(ms, if (ms == Math.floor(ms) && Math.abs(ms) < 1e15) ms.toLong() else null),
        )

        fun toJsonLine(): String = stringify(toJson())
    }

    class Options(
        val adapter: Adapter,
        val gate: ((Json.Obj) -> Json)? = null,
        val vault: Vault? = null,
        val audit: ((AuditEntry) -> Unit)? = null,
        val session: String = "wkweb",
        val maxNodes: Int = DEFAULT_MAX_NODES,
        val nowMillis: () -> Long = { System.currentTimeMillis() },
        val nanoTime: () -> Long = { System.nanoTime() },
    )

    /** Create the host. Refuses a contract-violating adapter (incl. focus theft / shared tab) immediately. */
    fun create(options: Options): Host {
        val errors = validateAdapterContract(options.adapter)
        if (errors.isNotEmpty()) {
            throw WkwebException(ERR_ADAPTER, "adapter_contract:${errors.joinToString(",")}")
        }
        return Host(options)
    }

    /** The `wkweb` host: 5 verbs over the wk_host/1 JSONL envelope, gate first, one audit line per frame. */
    class Host internal constructor(private val options: Options) {
        private val adapter: Adapter = options.adapter
        private val maxNodes: Int = if (options.maxNodes > 0) options.maxNodes else DEFAULT_MAX_NODES
        private val session: String = options.session

        private var gen = 0
        private var currentUrl: String? = null
        private var currentTitle: String = ""
        private var flat: List<FlatNode> = emptyList()
        private var byRef: Map<String, FlatNode> = emptyMap()
        private var truncated = false
        private var hasSnapshot = false
        private var seq = 0

        // Values resolved from the vault. A page may keep and show one (a plain field, a "show password" switch), so
        // every later snapshot is masked before it is stored: results and find never see them.
        private val secrets = ArrayList<String>()

        val generation: Int get() = gen
        val snapshot: Json.Obj get() = snapshotPayload()

        private class AuditDraft {
            var v: Long? = null
            var id: Json = Json.Null
            var op: String? = null
            var ref: String? = null
            var argKeys: List<String> = emptyList()
            var valueBytes: Int? = null
            var secret: Boolean = false
            var target: String? = null
        }

        private fun snapshotPayload(): Json.Obj = obj(
            "generation" to num(gen),
            "url" to strOrNull(publicUrl(currentUrl)),
            "title" to Json.Str(maskText(currentTitle)),
            "count" to num(flat.size),
            "truncated" to Json.Bool(truncated),
            "nodes" to Json.Arr(flat.map { it.toSnapshotJson() }),
        )

        private fun maskText(text: String): String {
            var out = text
            for (s in secrets) out = out.replace(s, REDACTED)
            return out
        }

        private fun maskValue(value: String?): String? {
            if (value == null) return null
            // a field with a length limit keeps only the start of what it was given
            if (value.length >= 4 && secrets.any { it.startsWith(value) }) return REDACTED
            return maskText(value)
        }

        private fun maskNode(node: FlatNode): FlatNode =
            node.copy(name = maskText(node.name), state = node.state.copy(value = maskValue(node.state.value)))

        /** Called before the adapter acts: if the re-snapshot then fails, no old ref can resolve and act again. */
        private fun dropSnapshot() {
            hasSnapshot = false
            flat = emptyList()
            byRef = emptyMap()
        }

        /** The page address without query, fragment or user info (SPEC §5.2). */
        private fun publicUrl(url: String?): String? {
            if (url == null) return null
            try {
                val uri = URI(url)
                val scheme = uri.scheme?.lowercase()
                if (scheme == "http" || scheme == "https") {
                    val host = (uri.host ?: uri.rawAuthority?.substringAfterLast('@'))?.lowercase()
                    if (!host.isNullOrEmpty()) {
                        val port = uri.port
                        val defaultPort = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
                        val origin = if (port != -1 && !defaultPort) "$scheme://$host:$port" else "$scheme://$host"
                        val path = if (uri.rawPath.isNullOrEmpty()) "/" else uri.rawPath
                        return maskText(origin + path)
                    }
                }
            } catch (_: URISyntaxException) {
                // not a full URL: fall through to the query/fragment strip
            }
            val cut = url.indexOfFirst { it == '?' || it == '#' }
            return maskText(if (cut >= 0) url.substring(0, cut) else url)
        }

        private fun adapterContext(op: String): AdapterContext = AdapterContext(session, op, gen)

        private inline fun <T> callAdapter(block: () -> T): T = try {
            block()
        } catch (_: Throwable) {
            // Adapter messages are never forwarded: they could echo a filled value or a secret.
            throw wkErr(ERR_ADAPTER, "adapter_error")
        }

        private fun checkGate(payload: Json.Obj) {
            val gate = options.gate ?: throw wkErr(ERR_GATE_DENIED, "gate_missing")
            val verdict: Json = try {
                gate(payload)
            } catch (_: Throwable) {
                throw wkErr(ERR_GATE_DENIED, "gate_error")
            }
            val allowed = verdict == Json.Bool(true) || (verdict is Json.Obj && verdict.fields["allow"] == Json.Bool(true))
            if (allowed) return
            val obj = verdict as? Json.Obj
            val codeField = (obj?.fields?.get("code") as? Json.Str)?.value
            val code = if (codeField != null && GATE_CODE_RE.matches(codeField)) codeField else ERR_GATE_DENIED
            val messageField = (obj?.fields?.get("message") as? Json.Str)?.value
            val message = messageField?.take(120) ?: "gate_denied"
            throw wkErr(code, message)
        }

        private fun refreshSnapshot(urlFallback: String?, op: String): Json.Obj {
            val snapFn = adapter.snapshot ?: throw wkErr(ERR_ADAPTER, "adapter_capability_unavailable")
            val ctx = adapterContext(op)
            val snap = callAdapter { snapFn(ctx) } ?: throw wkErr(ERR_ADAPTER, "adapter_bad_snapshot")
            val rawNodes = snap.nodes
            val nextGen = gen + 1
            val projected = when (adapter.kind) {
                "cdp" -> projectCdpAxTree(rawNodes, nextGen, maxNodes)
                "android" -> projectAndroidTree(rawNodes, nextGen, maxNodes)
                "canonical" -> projectCanonicalTree(rawNodes, nextGen, maxNodes)
                else -> throw wkErr(ERR_ADAPTER, "adapter_kind_invalid")
            }
            gen = nextGen
            currentUrl = snap.url ?: urlFallback ?: currentUrl
            currentTitle = snap.title ?: currentTitle
            val maskedFlat = projected.flat.map { maskNode(it) }
            val maskedByRef = LinkedHashMap<String, FlatNode>(maskedFlat.size)
            for (n in maskedFlat) if (n.ref != null) maskedByRef[n.ref] = n
            flat = maskedFlat
            byRef = maskedByRef
            truncated = projected.truncated
            hasSnapshot = true
            return snapshotPayload()
        }

        private fun resolveNode(ref: String): FlatNode {
            if (!hasSnapshot) throw wkErr(ERR_NO_SNAPSHOT, "no_snapshot")
            val m = REF_RE.matchEntire(ref) ?: throw wkErr(ERR_UNKNOWN_REF, "unknown_ref")
            val refGen = m.groupValues[2].toIntOrNull() ?: throw wkErr(ERR_UNKNOWN_REF, "unknown_ref")
            if (refGen != gen) throw wkErr(ERR_STALE_REF, "stale_ref")
            return byRef[ref] ?: throw wkErr(ERR_UNKNOWN_REF, "unknown_ref")
        }

        private fun resolveVaultSecret(handle: String): String {
            val value: String? = try {
                options.vault?.resolve(handle)
            } catch (_: Throwable) {
                throw wkErr(ERR_VAULT_UNAVAILABLE, "vault_denied")
            }
            if (value.isNullOrEmpty()) throw wkErr(ERR_VAULT_UNAVAILABLE, "vault_unavailable")
            if (utf8(value) > MAX_VALUE_BYTES) throw wkErr(ERR_LIMIT, "value_too_long")
            return value
        }

        private fun validateOpenUrl(input: Json?): Pair<String, String> {
            if (input !is Json.Str) throw wkErr(ERR_ARGS, "url_required")
            val url = input.value.trim()
            if (url.isEmpty()) throw wkErr(ERR_ARGS, "url_required")
            if (utf8(url) > MAX_URL_BYTES) throw wkErr(ERR_LIMIT, "url_too_long")
            if (CONTROL_RE.containsMatchIn(url)) throw wkErr(ERR_ARGS, "url_control_char")
            if (!SCHEME_RE.containsMatchIn(url)) throw wkErr(ERR_URL_SCHEME, "scheme_required")
            // Judge the scheme BEFORE parsing the rest: javascript:/file:/data:/... never reach the gate or adapter.
            val schemePrefix = SCHEME_RE.find(url)!!.value.dropLast(1).lowercase()
            if (schemePrefix != "http" && schemePrefix != "https") throw wkErr(ERR_URL_SCHEME, "scheme_not_allowed")
            val uri = try {
                URI(url)
            } catch (_: URISyntaxException) {
                throw wkErr(ERR_ARGS, "invalid_url")
            }
            val scheme = uri.scheme?.lowercase() ?: throw wkErr(ERR_ARGS, "invalid_url")
            if (scheme != "http" && scheme != "https") throw wkErr(ERR_URL_SCHEME, "scheme_not_allowed")
            val userInfo = uri.rawUserInfo
            if (!userInfo.isNullOrEmpty()) throw wkErr(ERR_URL_CREDENTIALS, "url_credentials_forbidden")
            val host = (uri.host ?: uri.rawAuthority?.substringAfterLast('@'))?.lowercase()
            if (host.isNullOrEmpty()) throw wkErr(ERR_ARGS, "invalid_url")
            val port = uri.port
            val defaultPort = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
            val origin = if (port != -1 && !defaultPort) "$scheme://$host:$port" else "$scheme://$host"
            return url to origin
        }

        private fun doOpen(args: Json.Obj, audit: AuditDraft): Json.Obj {
            val (openUrl, origin) = validateOpenUrl(args.fields["url"])
            audit.target = origin
            checkGate(
                obj(
                    "op" to Json.Str("open"), "cap" to Json.Str(CAP), "url" to Json.Str(openUrl),
                    "target" to Json.Str(origin), "args" to obj("url" to Json.Str(openUrl)),
                ),
            )
            val openFn = adapter.open ?: throw wkErr(ERR_ADAPTER, "adapter_capability_unavailable")
            val ctx = adapterContext("open")
            dropSnapshot()
            callAdapter { openFn(openUrl, ctx) }
            return refreshSnapshot(openUrl, "open")
        }

        private fun doState(args: Json.Obj): Json.Obj {
            checkGate(obj("op" to Json.Str("state"), "cap" to Json.Str(CAP), "args" to obj()))
            return refreshSnapshot(null, "state")
        }

        private class FindQuery {
            var role: String? = null
            var name: String? = null
            var text: String? = null
            var regex: Regex? = null
            var regexSource: String? = null
            var limit: Int = DEFAULT_FIND_LIMIT
            var includeHidden: Boolean = false
            var caseSensitive: Boolean = false
        }

        private fun parseFindArgs(args: Json.Obj): FindQuery {
            val out = FindQuery()
            for (key in listOf("role", "name", "text", "regex")) {
                val v = args.fields[key] ?: continue
                if (v !is Json.Str) throw wkErr(ERR_ARGS, "invalid_$key")
                if (v.value.length > MAX_REGEX_CHARS * 4) throw wkErr(ERR_LIMIT, "${key}_too_long")
            }
            args.fields["includeHidden"]?.let { v ->
                if (v !is Json.Bool) throw wkErr(ERR_ARGS, "invalid_includeHidden")
                out.includeHidden = v.value
            }
            args.fields["caseSensitive"]?.let { v ->
                if (v !is Json.Bool) throw wkErr(ERR_ARGS, "invalid_caseSensitive")
                out.caseSensitive = v.value
            }
            args.fields["limit"]?.let { v ->
                val whole = (v as? Json.Num)?.whole
                if (whole == null || whole < 1 || whole > MAX_FIND_LIMIT) throw wkErr(ERR_ARGS, "invalid_limit")
                out.limit = whole.toInt()
            }
            args.fields["role"]?.let { out.role = canonicalRole(it) }
            args.fields["name"]?.let { out.name = (it as Json.Str).value }
            args.fields["text"]?.let { out.text = (it as Json.Str).value }
            args.fields["regex"]?.let { v ->
                val src = (v as Json.Str).value
                if (src.isEmpty() || src.length > MAX_REGEX_CHARS) throw wkErr(ERR_ARGS, "invalid_regex")
                if (!boundedRegex(src)) throw wkErr(ERR_LIMIT, "regex_too_complex")
                out.regexSource = src
                out.regex = try {
                    Regex(src, if (out.caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
                } catch (_: Exception) {
                    throw wkErr(ERR_ARGS, "invalid_regex")
                }
            }
            return out
        }

        private fun doFind(args: Json.Obj): Json.Obj {
            val q = parseFindArgs(args)
            checkGate(
                obj(
                    "op" to Json.Str("find"), "cap" to Json.Str(CAP),
                    "args" to obj(
                        "role" to strOrNull(q.role),
                        "name" to strOrNull(q.name),
                        "text" to strOrNull(q.text),
                        "regex" to strOrNull(q.regexSource),
                        "limit" to num(q.limit),
                    ),
                ),
            )
            if (!hasSnapshot) throw wkErr(ERR_NO_SNAPSHOT, "no_snapshot")

            val lower: (String) -> String = if (q.caseSensitive) { s -> s } else { s -> s.lowercase() }
            val nq = q.name?.let(lower)
            val tq = q.text?.let(lower)

            val matched = ArrayList<FlatNode>()
            for (node in flat) {
                if (!q.includeHidden && node.state.hidden) continue
                if (q.role != null && node.role != q.role) continue
                val name = lower(node.name)
                if (nq != null && !name.contains(nq)) continue
                val safeValue = if (node.state.sensitive) "" else (node.state.value ?: "")
                val hayValue = lower(safeValue)
                if (tq != null && !name.contains(tq) && !hayValue.contains(tq)) continue
                val re = q.regex
                if (re != null && !re.containsMatchIn(node.name.take(MAX_REGEX_INPUT)) &&
                    !re.containsMatchIn(safeValue.take(MAX_REGEX_INPUT))) continue
                matched.add(node)
            }
            val total = matched.size
            val matches = matched.take(q.limit)
            return obj(
                "generation" to num(gen),
                "total" to num(total),
                "count" to num(matches.size),
                "matches" to Json.Arr(matches.map { it.toPublicJson() }),
            )
        }

        private fun doClick(args: Json.Obj, audit: AuditDraft): Json.Obj {
            val refVal = args.fields["ref"]
            if (refVal !is Json.Str || refVal.value.isEmpty()) throw wkErr(ERR_ARGS, "ref_required")
            val ref = refVal.value
            audit.ref = ref
            val node = resolveNode(ref)
            if ("click" !in node.actions) throw wkErr(ERR_ACTION_NOT_ALLOWED, "click_not_allowed")
            checkGate(
                obj(
                    "op" to Json.Str("click"), "cap" to Json.Str(CAP), "ref" to Json.Str(ref),
                    "node" to node.toPublicJson(), "args" to obj("ref" to Json.Str(ref)),
                ),
            )
            val clickFn = adapter.click ?: throw wkErr(ERR_ADAPTER, "adapter_capability_unavailable")
            val ctx = adapterContext("click")
            dropSnapshot()
            callAdapter { clickFn(node, ctx) }
            val snap = refreshSnapshot(null, "click")
            return merge(obj("clicked" to Json.Bool(true), "ref" to Json.Str(ref)), snap)
        }

        private fun doFill(args: Json.Obj, audit: AuditDraft): Json.Obj {
            val refVal = args.fields["ref"]
            if (refVal !is Json.Str || refVal.value.isEmpty()) throw wkErr(ERR_ARGS, "ref_required")
            val ref = refVal.value
            audit.ref = ref
            val hasValue = args.fields.containsKey("value")
            val hasVault = args.fields.containsKey("vault")
            val valueJson = args.fields["value"]
            val vaultJson = args.fields["vault"]
            if (hasValue && valueJson !is Json.Str) throw wkErr(ERR_ARGS, "invalid_value")
            if (hasVault && (vaultJson !is Json.Str || !VAULT_HANDLE_RE.matches(vaultJson.value))) {
                throw wkErr(ERR_ARGS, "invalid_vault_handle")
            }
            if (hasValue == hasVault) throw wkErr(ERR_ARGS, "value_or_vault_required")
            var plainBytes: Int? = null
            if (hasValue) {
                val bytes = utf8((valueJson as Json.Str).value)
                if (bytes > MAX_VALUE_BYTES) throw wkErr(ERR_LIMIT, "value_too_long")
                audit.valueBytes = bytes
                plainBytes = bytes
            }

            val node = resolveNode(ref)
            if ("fill" !in node.actions) throw wkErr(ERR_ACTION_NOT_ALLOWED, "fill_not_allowed")
            if (node.state.sensitive && hasValue) throw wkErr(ERR_SECRET_FORBIDDEN, "sensitive_value_requires_vault")

            val handle = (vaultJson as? Json.Str)?.value
            val gateArgs = if (hasVault) {
                obj("ref" to Json.Str(ref), "vault" to Json.Str(handle!!))
            } else {
                obj("ref" to Json.Str(ref), "value_bytes" to num(plainBytes!!))
            }
            checkGate(
                obj(
                    "op" to Json.Str("fill"), "cap" to Json.Str(CAP), "ref" to Json.Str(ref),
                    "node" to node.toPublicJson(),
                    "vault" to strOrNull(handle),
                    "value_bytes" to (plainBytes?.let { num(it) } ?: Json.Null),
                    "args" to gateArgs,
                ),
            )
            val fillFn = adapter.fill ?: throw wkErr(ERR_ADAPTER, "adapter_capability_unavailable")

            val value: String
            if (hasVault) {
                audit.secret = true
                value = resolveVaultSecret(handle!!)
                secrets.add(value)
                audit.valueBytes = utf8(value)
            } else {
                value = (valueJson as Json.Str).value
            }

            val ctx = adapterContext("fill")
            dropSnapshot()
            callAdapter { fillFn(node, value, ctx) }
            val snap = refreshSnapshot(null, "fill")
            return merge(
                obj(
                    "filled" to Json.Bool(true),
                    "ref" to Json.Str(ref),
                    "via" to Json.Str(if (hasVault) "vault" else "value"),
                ),
                snap,
            )
        }

        private fun merge(a: Json.Obj, b: Json.Obj): Json.Obj {
            val m = LinkedHashMap<String, Json>(a.fields.size + b.fields.size)
            m.putAll(a.fields)
            m.putAll(b.fields)
            return Json.Obj(m)
        }

        private fun executeOp(op: String, args: Json.Obj, audit: AuditDraft): Json.Obj = when (op) {
            "open" -> doOpen(args, audit)
            "state" -> doState(args)
            "find" -> doFind(args)
            "click" -> doClick(args, audit)
            "fill" -> doFill(args, audit)
            else -> throw wkErr(ERR_UNSUPPORTED_CAP, "unknown_operation", obj("scope" to Json.Str("op")))
        }

        /** Dispatch one parsed frame (object). Never throws: every failure is a response + one audit line. */
        fun dispatch(input: Json): Json.Obj = runDispatch(input, parseError = false)

        /** Dispatch one JSONL request line. Invalid JSON is `ERR_PARSE` (id null); never throws. */
        fun dispatch(line: String): Json.Obj {
            val frame = parseJson(line)
            return runDispatch(frame, parseError = frame == null)
        }

        /** JSONL round trip: one request line in, one response line out. */
        fun handleLine(line: String): String = stringify(dispatch(line))

        private fun runDispatch(frame: Json?, parseError: Boolean): Json.Obj {
            val started = options.nanoTime()
            val audit = AuditDraft()
            var id: Json = Json.Null
            var result: Json? = null
            var err: Json.Obj? = null

            try {
                if (parseError) throw wkErr(ERR_PARSE, "parse_error")
                if (frame !is Json.Obj) throw wkErr(ERR_FRAME, "frame_not_object")
                val idVal = frame.fields["id"]
                if (!validId(idVal)) throw wkErr(ERR_FRAME, "invalid_id")
                id = idVal ?: Json.Null
                audit.id = id
                val vWhole = (frame.fields["v"] as? Json.Num)?.whole
                if (vWhole != null) audit.v = vWhole
                if (vWhole == null || vWhole < 1) throw wkErr(ERR_FRAME, "invalid_version")
                if (vWhole != PROTOCOL_VERSION.toLong()) {
                    throw wkErr(
                        ERR_VERSION, "unsupported_version",
                        obj("supported_versions" to Json.Arr(listOf(num(PROTOCOL_VERSION)))),
                    )
                }
                val capVal = frame.fields["cap"]
                if (capVal !is Json.Str || !NAME_RE.matches(capVal.value)) throw wkErr(ERR_FRAME, "invalid_cap")
                if (capVal.value != CAP && capVal.value != CAP_ALIAS) {
                    throw wkErr(ERR_UNSUPPORTED_CAP, "unknown_capability", obj("scope" to Json.Str("cap")))
                }
                val opVal = frame.fields["op"]
                if (opVal !is Json.Str || !NAME_RE.matches(opVal.value)) throw wkErr(ERR_FRAME, "invalid_op")
                audit.op = opVal.value
                if (opVal.value !in VERBS) {
                    throw wkErr(ERR_UNSUPPORTED_CAP, "unknown_operation", obj("scope" to Json.Str("op")))
                }
                val argsVal = frame.fields["args"]
                val args: Json.Obj = when {
                    argsVal == null -> obj()
                    argsVal is Json.Obj -> argsVal
                    else -> throw wkErr(ERR_FRAME, "args_not_object")
                }
                audit.argKeys = args.fields.keys.sorted()
                result = executeOp(opVal.value, args, audit)
            } catch (e: WkwebException) {
                err = e.toErrJson()
            } catch (_: Throwable) {
                err = obj("code" to Json.Str(ERR_INTERNAL), "message" to Json.Str("internal_error"))
            }

            val ok = err == null
            val response = obj(
                "v" to num(PROTOCOL_VERSION),
                "id" to id,
                "ok" to Json.Bool(ok),
                "result" to (if (ok) result!! else Json.Null),
                "err" to (err ?: Json.Null),
            )
            val bytes = if (ok) utf8(stringify(result!!)) else 0
            val entry = AuditEntry(
                seq = ++seq,
                ts = Instant.ofEpochMilli(options.nowMillis()).toString(),
                session = session,
                v = audit.v,
                id = audit.id,
                op = audit.op,
                decision = if (ok) "allow" else "deny",
                err = (err?.fields?.get("code") as? Json.Str)?.value,
                ref = audit.ref,
                argKeys = audit.argKeys,
                valueBytes = audit.valueBytes,
                secret = audit.secret,
                target = audit.target,
                bytes = bytes,
                ms = Math.round((options.nanoTime() - started) / 1_000_000.0 * 1000.0) / 1000.0,
            )
            try {
                options.audit?.invoke(entry)
            } catch (_: Throwable) {
                /* an audit sink failure never changes the response */
            }
            return response
        }

        private fun validId(idVal: Json?): Boolean = when (idVal) {
            is Json.Num -> idVal.whole != null && idVal.whole >= 0
            is Json.Str -> idVal.value.length in 1..64
            else -> false
        }
    }
}
