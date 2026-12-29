package kr.kivilab.appbot.ui

import java.io.File

/**
 * `ui.render/v1` declarative UI slot host: strict JSON parser, validator/normalizer and
 * slot-ID patch applier. Pure JVM + Kotlin stdlib only — zero Android types, zero org.json —
 * so the same source compiles in the app, in the `jvmhost` JVM target and in fast unit tests.
 *
 * Mirrors `experiments/wk-ui-slot/ui_slot.mjs` (SCHEMA.md) 1:1:
 *  - slot types are fixed to 4 (`hint`, `badge_row`, `card`, `action_button`);
 *  - `<` / `>` (`html_char`), `javascript:` / `vbscript:` / `data:text/html` / `on…=` (`dangerous_text`),
 *    control characters (`control_char`) and bidi / zero-width override characters (`bidi_char`) are rejected;
 *  - colors are 5 semantic `tone` tokens only (`neutral|info|ok|warn|danger`);
 *  - `action` must be in the 10-entry host allowlist; unknown fields are ignored (forward-compatible)
 *    with an `unknown_field` warning; unknown slot `type` is rejected;
 *  - document budgets: 64 slots, 8 action buttons, 8 badges per row, 1,024 code points, 256 tokens,
 *    8,192 UTF-8 bytes of canonical JSON;
 *  - [applyPatch] is atomic per slot ID, `revision` must increase, untouched slots keep identity.
 *
 * Nothing here renders or executes guest content: it only produces a normalized, validated document
 * whose text is drawn by `UiSlotRenderer.kt`'s Compose `Text` nodes (no HTML / WebView / script).
 */
object UiSlotHost {
    const val SCHEMA_ID = "ui.render/v1"
    val SLOT_TYPES: List<String> = listOf("hint", "badge_row", "card", "action_button")
    val TONES: List<String> = listOf("neutral", "info", "ok", "warn", "danger")
    val ACTIONS: List<String> = listOf(
        "wkhush.send", "wkhush.stop", "wkhush.clear", "wkhush.copy", "wkhush.records",
        "wkhush.keyboard", "wkhush.review", "nav.back", "nav.home", "noop",
    )

    const val MAX_SLOTS = 64
    const val MAX_BADGES = 8
    const val MAX_ACTIONS = 8
    const val MAX_OPS = 32
    const val MAX_ID_CHARS = 64
    const val MAX_SCREEN_CHARS = 48
    const val MAX_REVISION = 1_000_000_000L
    const val MAX_CHARS = 1_024
    const val MAX_TOKENS = 256
    const val MAX_BYTES = 8_192
    /** Host-side file read cap (the validated document itself is at most [MAX_BYTES]). */
    const val MAX_FILE_BYTES = 64 * 1024

    private const val MAX_JSON_DEPTH = 32
    private const val MAX_PARSED_JSON_CHARS = 1_000_000

    private data class Limit(val min: Int, val max: Int)
    private val DOC_TITLE = Limit(1, 40)
    private val HINT_TEXT = Limit(1, 160)
    private val BADGE_TEXT = Limit(1, 48)
    private val CARD_TITLE = Limit(1, 80)
    private val CARD_BODY = Limit(1, 320)
    private val CARD_FOOTER = Limit(1, 80)
    private val ACTION_LABEL = Limit(1, 24)
    private const val CARD_BODY_DEFAULT_MAX_LINES = 4

    private val ID_RE = Regex("^[a-z][a-z0-9]*([._-][a-z0-9]+)*$")
    private val SCREEN_RE = Regex("^[a-z][a-z0-9_]*$")
    private val DANGEROUS_RE = Regex("(?:javascript\\s*:|vbscript\\s*:|data\\s*:\\s*text/html|\\bon[a-z]{2,}\\s*=)", RegexOption.IGNORE_CASE)
    /** Stripped before the dangerous_text probe: zero-width, soft hyphen, Arabic letter mark, bidi controls, BOM. */
    private val INVISIBLE_RE = Regex("[\\u00AD\\u061C\\u200B-\\u200F\\u202A-\\u202E\\u2060\\u2066-\\u2069\\uFEFF]")
    /** Unknown fields a document or patch may carry and have ignored. */
    const val MAX_UNKNOWN_KEYS = 32
    private val WS_SPLIT = Regex("[\\s\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]+")

    // ---------------------------------------------------------------- public model

    data class Issue(val code: String, val path: String, val message: String)

    data class Stats(val slots: Int, val chars: Int, val tokens: Int, val bytes: Int)

    data class Options(val clampUnknownAction: Boolean = false)

    data class Badge(val text: String, val tone: String)

    sealed class Slot {
        abstract val id: String
        data class Hint(override val id: String, val text: String, val tone: String) : Slot()
        data class BadgeRow(override val id: String, val badges: List<Badge>) : Slot()
        data class Card(
            override val id: String,
            val title: String?,
            val body: String?,
            val footer: String?,
            val tone: String,
            val maxLines: Int?,
        ) : Slot()
        data class ActionButton(
            override val id: String,
            val label: String,
            val action: String,
            val enabled: Boolean,
            val tone: String,
        ) : Slot()
    }

    data class Doc(
        val schema: String,
        val screen: String,
        val title: String?,
        val revision: Long,
        val slots: List<Slot>,
    )

    data class Validation(
        val ok: Boolean,
        val errors: List<Issue>,
        val warnings: List<Issue>,
        val doc: Doc?,
        val stats: Stats,
    )

    data class PatchResult(
        val ok: Boolean,
        val errors: List<Issue>,
        val warnings: List<Issue>,
        val doc: Doc?,
        val changed: List<String>,
        val revision: Long?,
        val stats: Stats?,
    )

    /** Minimal JSON value tree (strict parser input / canonical serializer output). */
    sealed class Json {
        object Null : Json()
        data class Bool(val value: Boolean) : Json()
        /** [whole] is non-null when the number is an integer value representable as Long (JS `Number.isInteger`). */
        data class Num(val value: Double, val whole: Long?) : Json()
        data class Str(val value: String) : Json()
        data class Arr(val items: List<Json>) : Json()
        data class Obj(val fields: LinkedHashMap<String, Json>) : Json()
    }

    // ---------------------------------------------------------------- entry points

    /**
     * Validate a JSON document text. Never throws: invalid JSON, null, arrays or primitives
     * return `ok=false` with `doc=null`, exactly like `validateSlot()` in `ui_slot.mjs`.
     */
    fun validateJson(json: String?, options: Options = Options()): Validation {
        if (json == null) return rejectJson("document must be a JSON object")
        if (json.length > MAX_PARSED_JSON_CHARS) return rejectJson("document must be a JSON object")
        val parsed = JsonParser(json).parse() ?: return rejectJson("document must be a JSON object")
        return validate(parsed, options)
    }

    /** Validate an already-parsed JSON value. */
    fun validate(value: Json?, options: Options = Options()): Validation {
        val unknown = UnknownBudget()
        val errors = ArrayList<Issue>()
        val warnings = ArrayList<Issue>()
        val clampUnknownAction = options.clampUnknownAction
        if (value !is Json.Obj) {
            pushErr(errors, "bad_type", "$", "document must be a JSON object")
            return Validation(false, errors, warnings, null, Stats(0, 0, 0, 0))
        }
        val obj = value.fields
        checkUnknown(obj, listOf("schema", "screen", "title", "revision", "slots"), "", warnings, unknown, errors)

        val schema = obj["schema"]
        if (schema !is Json.Str || schema.value != SCHEMA_ID) {
            pushErr(errors, "bad_schema", "$.schema", "schema must be \"$SCHEMA_ID\"")
        }

        var screen = ""
        val screenValue = obj["screen"]
        if (screenValue !is Json.Str || screenValue.value.length < 1 || screenValue.value.length > MAX_SCREEN_CHARS ||
            !SCREEN_RE.matches(screenValue.value)
        ) {
            pushErr(errors, "bad_screen", "$.screen", "screen must match ${SCREEN_RE.pattern} (1..$MAX_SCREEN_CHARS chars)")
            screen = if (screenValue is Json.Str) screenValue.value else ""
        } else {
            screen = screenValue.value
        }

        val title: String? = if (obj.containsKey("title")) {
            checkText(obj["title"], "$.title", DOC_TITLE, false, 1, errors)
        } else null

        var revision = 0L
        if (obj.containsKey("revision")) {
            val r = obj["revision"]
            val whole = (r as? Json.Num)?.whole
            if (whole == null || whole < 0L || whole > MAX_REVISION) {
                pushErr(errors, "bad_revision", "$.revision", "revision must be an integer 0..$MAX_REVISION")
            } else {
                revision = whole
            }
        }

        val slots = ArrayList<Slot>()
        val seen = HashSet<String>()
        var actionCount = 0
        val slotsValue = obj["slots"]
        if (slotsValue !is Json.Arr) {
            pushErr(errors, "bad_type", "$.slots", "slots must be an array")
        } else {
            if (slotsValue.items.size > MAX_SLOTS) {
                pushErr(errors, "too_many_slots", "$.slots", "max $MAX_SLOTS slots")
            }
            val count = minOf(slotsValue.items.size, MAX_SLOTS)
            for (i in 0 until count) {
                val base = "$.slots[$i]"
                val slot = normalizeSlot(slotsValue.items[i], base, warnings, errors, clampUnknownAction, unknown) ?: continue
                if (!seen.add(slot.id)) {
                    pushErr(errors, "duplicate_id", "$base.id", "duplicate slot id '${slot.id}'")
                }
                if (slot is Slot.ActionButton) actionCount += 1
                slots.add(slot)
            }
            if (actionCount > MAX_ACTIONS) {
                pushErr(errors, "too_many_actions", "$.slots", "max $MAX_ACTIONS action_button slots")
            }
        }

        val normalized = Doc(schema = SCHEMA_ID, screen = screen, title = title, revision = revision, slots = slots)
        val stats = computeStats(normalized)
        checkBudget(stats, errors)
        val ok = errors.isEmpty()
        return Validation(ok, errors, warnings, if (ok) normalized else null, stats)
    }

    /**
     * Apply an `ui.render/v1` slot patch to a previous normalized document.
     * Atomic: any invalid op rejects the whole patch (`ok=false`, `doc=null`).
     * The previous [Doc] object and every untouched [Slot] instance are left untouched
     * (identity preserved — callers compare with `===`/`==` to recompose only changed slots).
     */
    fun applyPatch(prev: Doc, patchJson: String?): PatchResult {
        if (patchJson == null || patchJson.length > MAX_PARSED_JSON_CHARS) {
            return rejected(listOf(Issue("bad_type", "$", "patch must be a JSON object")), emptyList())
        }
        val parsed = JsonParser(patchJson).parse()
        if (parsed == null) return rejected(listOf(Issue("bad_type", "$", "patch must be a JSON object")), emptyList())
        return applyPatch(prev, parsed)
    }

    fun applyPatch(prev: Doc, patch: Json?): PatchResult {
        val unknown = UnknownBudget()
        val errors = ArrayList<Issue>()
        val warnings = ArrayList<Issue>()

        val base = validateJson(canonicalJson(prev))
        if (!base.ok) {
            pushErr(errors, "invalid_prev", "$prev",
                "previous document is invalid (${base.errors.joinToString(", ") { it.code }})")
            return rejected(errors, warnings)
        }
        val pd = base.doc!!

        if (patch !is Json.Obj) {
            pushErr(errors, "bad_type", "$", "patch must be a JSON object")
            return rejected(errors, warnings)
        }
        val po = patch.fields
        checkUnknown(po, listOf("schema", "screen", "revision", "ops"), "", warnings, unknown, errors)
        val patchSchema = po["schema"]
        if (patchSchema !is Json.Str || patchSchema.value != SCHEMA_ID) {
            pushErr(errors, "bad_schema", "$.schema", "schema must be \"$SCHEMA_ID\"")
        }
        val patchScreen = po["screen"]
        if (patchScreen !is Json.Str || patchScreen.value != pd.screen) {
            pushErr(errors, "screen_mismatch", "$.screen", "patch screen must match '${pd.screen}'")
        }

        var nextRevision = pd.revision + 1
        val revValue = po["revision"]
        val revWhole = (revValue as? Json.Num)?.whole
        if (revWhole == null || revWhole < 0L || revWhole > MAX_REVISION) {
            pushErr(errors, "bad_revision", "$.revision", "revision must be an integer 0..$MAX_REVISION")
        } else if (revWhole <= pd.revision) {
            pushErr(errors, "stale_revision", "$.revision", "revision $revWhole must be greater than ${pd.revision}")
        } else {
            nextRevision = revWhole
        }

        val opsValue = po["ops"]
        if (opsValue !is Json.Arr || opsValue.items.isEmpty()) {
            pushErr(errors, "bad_type", "$.ops", "ops must be a non-empty array")
        } else if (opsValue.items.size > MAX_OPS) {
            pushErr(errors, "too_many_ops", "$.ops", "max $MAX_OPS ops")
        }
        if (errors.isNotEmpty()) return rejected(errors, warnings)

        // Reuse the caller's own Slot instances where validation produced equal content
        // (mirrors ui_slot.mjs `sameJson(orig, ns) ? orig : ns`) — untouched slots keep identity.
        val slots = ArrayList<Slot>(pd.slots.size)
        for (i in pd.slots.indices) {
            val ns = pd.slots[i]
            val orig = prev.slots.getOrNull(i)
            slots.add(if (orig != null && orig == ns) orig else ns)
        }
        val seenIds = HashSet<String>()
        for (s in slots) seenIds.add(s.id)
        val changed = ArrayList<String>()
        fun markChanged(id: String) { if (id !in changed) changed.add(id) }

        val ops = (opsValue as Json.Arr).items
        for (i in ops.indices) {
            val basePath = "$.ops[$i]"
            val op = ops[i]
            if (op !is Json.Obj) {
                pushErr(errors, "bad_type", basePath, "op must be an object")
                continue
            }
            val of = op.fields
            when (val kind = (of["op"] as? Json.Str)?.value) {
                "replace" -> {
                    checkUnknown(of, listOf("op", "id", "slot"), basePath, warnings, unknown, errors)
                    val id = (of["id"] as? Json.Str)?.value
                    val idx = if (id != null) slots.indexOfFirst { it.id == id } else -1
                    if (idx < 0) {
                        pushErr(errors, "missing_slot", "$basePath.id", "slot '${id ?: "null"}' not found")
                        continue
                    }
                    val slotValue = of["slot"]
                    if (slotValue !is Json.Obj) {
                        pushErr(errors, "bad_type", "$basePath.slot", "slot must be an object")
                        continue
                    }
                    val slotId = (slotValue.fields["id"] as? Json.Str)?.value
                    if (slotId != id) {
                        pushErr(errors, "id_mismatch", "$basePath.slot.id", "slot.id must equal '$id'")
                        continue
                    }
                    val before = errors.size
                    val normalized = normalizeSlot(slotValue, "$basePath.slot", warnings, errors, false, unknown)
                    if (errors.size > before || normalized == null) continue
                    slots[idx] = normalized
                    markChanged(normalized.id)
                }
                "update" -> {
                    checkUnknown(of, listOf("op", "id", "fields"), basePath, warnings, unknown, errors)
                    val id = (of["id"] as? Json.Str)?.value
                    val idx = if (id != null) slots.indexOfFirst { it.id == id } else -1
                    if (idx < 0) {
                        pushErr(errors, "missing_slot", "$basePath.id", "slot '${id ?: "null"}' not found")
                        continue
                    }
                    val fieldsValue = of["fields"]
                    if (fieldsValue !is Json.Obj) {
                        pushErr(errors, "bad_type", "$basePath.fields", "fields must be an object")
                        continue
                    }
                    val existing = slots[idx]
                    val ff = fieldsValue.fields
                    if (ff.containsKey("type") && !(ff["type"] is Json.Str && (ff["type"] as Json.Str).value == typeName(existing))) {
                        pushErr(errors, "type_change_forbidden", "$basePath.fields.type", "update cannot change a slot type (use replace)")
                        continue
                    }
                    if (ff.containsKey("id") && !(ff["id"] is Json.Str && (ff["id"] as Json.Str).value == existing.id)) {
                        pushErr(errors, "id_change_forbidden", "$basePath.fields.id", "update cannot change a slot id")
                        continue
                    }
                    val merged = LinkedHashMap(slotToJson(existing))
                    merged.putAll(ff)
                    merged["id"] = Json.Str(existing.id)
                    merged["type"] = Json.Str(typeName(existing))
                    val before = errors.size
                    val normalized = normalizeSlot(Json.Obj(merged), "$basePath.fields", warnings, errors, false, unknown)
                    if (errors.size > before || normalized == null) continue
                    slots[idx] = normalized
                    markChanged(normalized.id)
                }
                "insert" -> {
                    checkUnknown(of, listOf("op", "slot", "after", "before"), basePath, warnings, unknown, errors)
                    val slotValue = of["slot"]
                    if (slotValue !is Json.Obj) {
                        pushErr(errors, "bad_type", "$basePath.slot", "slot must be an object")
                        continue
                    }
                    val before = errors.size
                    val normalized = normalizeSlot(slotValue, "$basePath.slot", warnings, errors, false, unknown)
                    if (errors.size > before || normalized == null) continue
                    if (normalized.id in seenIds) {
                        pushErr(errors, "duplicate_id", "$basePath.slot.id", "duplicate slot id '${normalized.id}'")
                        continue
                    }
                    val hasAfter = of.containsKey("after")
                    val hasBefore = of.containsKey("before")
                    if (hasAfter && hasBefore) {
                        pushErr(errors, "bad_patch", basePath, "after and before are mutually exclusive")
                        continue
                    }
                    var at = slots.size
                    if (hasAfter) {
                        val afterId = (of["after"] as? Json.Str)?.value
                        val ai = if (afterId != null) slots.indexOfFirst { it.id == afterId } else -1
                        if (ai < 0) {
                            pushErr(errors, "missing_slot", "$basePath.after", "slot '${afterId ?: "null"}' not found")
                            continue
                        }
                        at = ai + 1
                    } else if (hasBefore) {
                        val beforeId = (of["before"] as? Json.Str)?.value
                        val bi = if (beforeId != null) slots.indexOfFirst { it.id == beforeId } else -1
                        if (bi < 0) {
                            pushErr(errors, "missing_slot", "$basePath.before", "slot '${beforeId ?: "null"}' not found")
                            continue
                        }
                        at = bi
                    }
                    slots.add(at, normalized)
                    seenIds.add(normalized.id)
                    markChanged(normalized.id)
                }
                "remove" -> {
                    checkUnknown(of, listOf("op", "id"), basePath, warnings, unknown, errors)
                    val id = (of["id"] as? Json.Str)?.value
                    val idx = if (id != null) slots.indexOfFirst { it.id == id } else -1
                    if (idx < 0) {
                        pushErr(errors, "missing_slot", "$basePath.id", "slot '${id ?: "null"}' not found")
                        continue
                    }
                    val removed = slots.removeAt(idx)
                    seenIds.remove(removed.id)
                    markChanged(removed.id)
                }
                else -> pushErr(errors, "unknown_op", "$basePath.op", "op must be replace|update|insert|remove")
            }
        }

        if (errors.isNotEmpty()) return rejected(errors, warnings)

        if (slots.size > MAX_SLOTS) pushErr(errors, "too_many_slots", "$.slots", "max $MAX_SLOTS slots")
        val actionCount = slots.count { it is Slot.ActionButton }
        if (actionCount > MAX_ACTIONS) {
            pushErr(errors, "too_many_actions", "$.slots", "max $MAX_ACTIONS action_button slots")
        }
        if (errors.isNotEmpty()) return rejected(errors, warnings)

        val candidate = Doc(schema = SCHEMA_ID, screen = pd.screen, title = pd.title, revision = nextRevision, slots = slots)
        val stats = computeStats(candidate)
        checkBudget(stats, errors)
        if (errors.isNotEmpty()) return rejected(errors, warnings)

        return PatchResult(true, emptyList(), warnings, candidate, changed, nextRevision, stats)
    }

    /**
     * Host file loader with a quiet fallback: missing, oversized, unreadable or invalid files
     * return `null` (the caller keeps drawing the existing UI). Never throws.
     */
    fun loadFromFile(file: File?): Doc? = try {
        if (file == null || !file.isFile || file.length() > MAX_FILE_BYTES) null
        else loadFromJson(file.readText(Charsets.UTF_8))
    } catch (_: Exception) {
        null
    }

    /** Parse + validate one JSON text; anything invalid returns `null`. Never throws. */
    fun loadFromJson(json: String?): Doc? = try {
        if (json == null || json.length > MAX_PARSED_JSON_CHARS) null
        else validateJson(json).takeIf { it.ok }?.doc
    } catch (_: Exception) {
        null
    }

    // ---------------------------------------------------------------- normalization (mirrors ui_slot.mjs)

    private fun normalizeSlot(
        slot: Json?,
        base: String,
        warnings: MutableList<Issue>,
        errors: MutableList<Issue>,
        clampUnknownAction: Boolean,
        unknown: UnknownBudget,
    ): Slot? {
        if (slot !is Json.Obj) {
            pushErr(errors, "bad_type", base, "slot must be an object")
            return null
        }
        val o = slot.fields
        val id = checkId(o["id"], "$base.id", errors)
        val typeValue = o["type"]
        val type = (typeValue as? Json.Str)?.value
        if (type == null || type !in SLOT_TYPES) {
            pushErr(errors, "unknown_type", "$base.type", "type must be one of ${SLOT_TYPES.joinToString("|")}")
            return null
        }

        when (type) {
            "hint" -> {
                checkUnknown(o, listOf("id", "type", "text", "tone"), base, warnings, unknown, errors)
                val text = checkText(o["text"], "$base.text", HINT_TEXT, false, 1, errors)
                val tone = checkTone(o["tone"], "$base.tone", errors)
                return Slot.Hint(id, text ?: "", tone)
            }
            "badge_row" -> {
                checkUnknown(o, listOf("id", "type", "badges"), base, warnings, unknown, errors)
                val badges = ArrayList<Badge>()
                val raw = o["badges"]
                if (raw !is Json.Arr) {
                    pushErr(errors, "bad_type", "$base.badges", "badges must be an array")
                } else {
                    if (raw.items.isEmpty()) pushErr(errors, "too_short", "$base.badges", "needs at least 1 badge")
                    if (raw.items.size > MAX_BADGES) pushErr(errors, "too_many", "$base.badges", "max $MAX_BADGES badges")
                    val count = minOf(raw.items.size, MAX_BADGES)
                    for (i in 0 until count) {
                        val bp = "$base.badges[$i]"
                        val b = raw.items[i]
                        if (b !is Json.Obj) {
                            pushErr(errors, "bad_type", bp, "badge must be an object")
                            continue
                        }
                        checkUnknown(b.fields, listOf("text", "tone"), bp, warnings, unknown, errors)
                        val text = checkText(b.fields["text"], "$bp.text", BADGE_TEXT, false, 1, errors)
                        val tone = checkTone(b.fields["tone"], "$bp.tone", errors)
                        badges.add(Badge(text ?: "", tone))
                    }
                }
                return Slot.BadgeRow(id, badges)
            }
            "card" -> {
                checkUnknown(o, listOf("id", "type", "title", "body", "footer", "tone", "maxLines"), base, warnings, unknown, errors)
                var maxLines = CARD_BODY_DEFAULT_MAX_LINES
                var maxLinesValid = false
                if (o.containsKey("maxLines")) {
                    val ml = (o["maxLines"] as? Json.Num)?.whole
                    if (ml == null || ml < 1L || ml > 6L) {
                        pushErr(errors, "bad_int", "$base.maxLines", "maxLines must be an integer 1..6")
                    } else {
                        maxLines = ml.toInt()
                        maxLinesValid = true
                    }
                }
                val hasTitle = o.containsKey("title")
                val hasBody = o.containsKey("body")
                val hasFooter = o.containsKey("footer")
                val title = if (hasTitle) checkText(o["title"], "$base.title", CARD_TITLE, false, 1, errors) else null
                val body = if (hasBody) checkText(o["body"], "$base.body", CARD_BODY, true, maxLines, errors) else null
                val footer = if (hasFooter) checkText(o["footer"], "$base.footer", CARD_FOOTER, false, 1, errors) else null
                val tone = checkTone(o["tone"], "$base.tone", errors)
                if (!hasTitle && !hasBody) {
                    pushErr(errors, "missing_field", base, "card needs title or body")
                }
                return Slot.Card(id, if (hasTitle) title else null, if (hasBody) body else null,
                    if (hasFooter) footer else null, tone, if (maxLinesValid) maxLines else null)
            }
            else -> { // action_button
                checkUnknown(o, listOf("id", "type", "label", "action", "enabled", "tone"), base, warnings, unknown, errors)
                val label = checkText(o["label"], "$base.label", ACTION_LABEL, false, 1, errors)
                var action = "noop"
                var clamped = false
                val actionValue = o["action"]
                if (actionValue !is Json.Str || actionValue.value.isEmpty()) {
                    pushErr(errors, "missing_field", "$base.action", "action is required")
                } else if (actionValue.value !in ACTIONS) {
                    if (clampUnknownAction) {
                        pushWarn(warnings, "unknown_action_clamped", "$base.action",
                            "unknown action '${actionValue.value}' clamped to 'noop' (disabled)")
                        action = "noop"
                        clamped = true
                    } else {
                        pushErr(errors, "unknown_action", "$base.action", "action must be in the allowlist (${ACTIONS.joinToString("|")})")
                        action = actionValue.value
                    }
                } else {
                    action = actionValue.value
                }
                var enabled = true
                if (o.containsKey("enabled")) {
                    val e = o["enabled"]
                    if (e !is Json.Bool) pushErr(errors, "bad_type", "$base.enabled", "enabled must be a boolean")
                    else enabled = e.value
                }
                if (clamped) enabled = false
                val tone = checkTone(o["tone"], "$base.tone", errors)
                return Slot.ActionButton(id, label ?: "", action, enabled, tone)
            }
        }
    }

    private fun checkText(
        value: Json?,
        path: String,
        limit: Limit,
        allowNewlines: Boolean,
        maxLines: Int,
        errors: MutableList<Issue>,
    ): String? {
        if (value !is Json.Str) {
            pushErr(errors, "bad_type", path, "must be a string")
            return null
        }
        val s = value.value
        val cps = s.codePoints().toArray()
        if (cps.size < limit.min) pushErr(errors, "too_short", path, "length ${cps.size} < min ${limit.min}")
        if (cps.size > limit.max) pushErr(errors, "too_long", path, "length ${cps.size} > max ${limit.max}")

        if (s.indexOf('<') >= 0 || s.indexOf('>') >= 0) {
            pushErr(errors, "html_char", path, "must not contain < or >")
        }
        // also with invisible characters removed and space removed or collapsed, so a split keyword is still seen
        val visible = s.replace(INVISIBLE_RE, "")
        if (listOf(s, visible, visible.replace(WS_SPLIT, ""), visible.replace(WS_SPLIT, " ")).any(DANGEROUS_RE::containsMatchIn)) {
            pushErr(errors, "dangerous_text", path, "must not contain script / URL / event-handler text")
        }

        var control = false
        var bidi = false
        var surrogate = false
        var lines = 1
        for (c in cps) {
            if (c == 0x0a) {
                if (allowNewlines) lines += 1 else control = true
                continue
            }
            // a paired surrogate arrives here as one code point above 0xFFFF; a lone one stays in this range
            if (c in 0xd800..0xdfff) { surrogate = true; continue }
            if (c < 0x20 || c == 0x7f || (c in 0x80..0x9f) || c == 0x2028 || c == 0x2029) control = true
            else if ((c in 0x202a..0x202e) || (c in 0x2066..0x2069) || c == 0x200e || c == 0x200f || c == 0xfeff ||
                (c in 0x200b..0x200d) || c == 0x2060 || c == 0x00ad || c == 0x061c) bidi = true
        }
        if (control) pushErr(errors, "control_char", path, "control characters are rejected")
        if (bidi) pushErr(errors, "bidi_char", path, "bidi / zero-width override characters are rejected")
        if (surrogate) pushErr(errors, "lone_surrogate", path, "lone UTF-16 surrogates are rejected")
        if (lines > maxLines) pushErr(errors, "too_many_lines", path, "$lines lines > max $maxLines")
        return s
    }

    private fun checkTone(value: Json?, path: String, errors: MutableList<Issue>): String {
        if (value == null) return "neutral" // absent (a JSON null is rejected below)
        if (value !is Json.Str || value.value !in TONES) {
            pushErr(errors, "bad_color", path, "tone must be one of ${TONES.joinToString("|")} (raw color / CSS is rejected)")
            return "neutral"
        }
        return value.value
    }

    private fun checkId(value: Json?, path: String, errors: MutableList<Issue>): String {
        if (value !is Json.Str || value.value.isEmpty() || value.value.length > MAX_ID_CHARS || !ID_RE.matches(value.value)) {
            pushErr(errors, "bad_id", path, "id must match ${ID_RE.pattern} (1..$MAX_ID_CHARS chars)")
            return if (value is Json.Str) value.value else ""
        }
        return value.value
    }

    private class UnknownBudget(var seen: Int = 0, var over: Boolean = false)

    private fun checkUnknown(obj: Map<String, Json>, allowed: List<String>, path: String, warnings: MutableList<Issue>,
                             budget: UnknownBudget, errors: MutableList<Issue>) {
        for (key in obj.keys) {
            if (key in allowed) continue
            if (budget.over) return
            if (budget.seen >= MAX_UNKNOWN_KEYS) {
                budget.over = true
                pushErr(errors, "too_many_unknown_fields", "$", "more than $MAX_UNKNOWN_KEYS unknown fields")
                return
            }
            budget.seen += 1
            val p = if (path.isEmpty()) key else "$path.$key"
            pushWarn(warnings, "unknown_field", p, "unknown field '$key' ignored (v1 forward-compatible)")
        }
    }

    private fun pushErr(errors: MutableList<Issue>, code: String, path: String, message: String) {
        if (errors.any { it.code == code && it.path == path }) return
        errors.add(Issue(code, path, message))
    }

    private fun pushWarn(warnings: MutableList<Issue>, code: String, path: String, message: String) {
        if (warnings.any { it.code == code && it.path == path }) return
        warnings.add(Issue(code, path, message))
    }

    private fun typeName(slot: Slot): String = when (slot) {
        is Slot.Hint -> "hint"
        is Slot.BadgeRow -> "badge_row"
        is Slot.Card -> "card"
        is Slot.ActionButton -> "action_button"
    }

    private fun rejectJson(message: String): Validation =
        Validation(false, listOf(Issue("bad_type", "$", message)), emptyList(), null, Stats(0, 0, 0, 0))

    private fun rejected(errors: List<Issue>, warnings: List<Issue>): PatchResult =
        PatchResult(false, errors, warnings, null, emptyList(), null, null)

    // ---------------------------------------------------------------- stats / budget

    private fun computeStats(doc: Doc): Stats {
        var chars = 0
        var tokens = 0
        fun add(s: String?) {
            if (s == null) return
            chars += s.codePoints().count().toInt()
            tokens += s.split(WS_SPLIT).count { it.isNotEmpty() }
        }
        add(doc.title)
        for (slot in doc.slots) {
            when (slot) {
                is Slot.Hint -> add(slot.text)
                is Slot.BadgeRow -> for (b in slot.badges) add(b.text)
                is Slot.Card -> { add(slot.title); add(slot.body); add(slot.footer) }
                is Slot.ActionButton -> add(slot.label)
            }
        }
        val bytes = canonicalJson(doc).toByteArray(Charsets.UTF_8).size
        return Stats(doc.slots.size, chars, tokens, bytes)
    }

    private fun checkBudget(stats: Stats, errors: MutableList<Issue>) {
        if (stats.chars > MAX_CHARS) pushErr(errors, "too_many_chars", "$", "total chars ${stats.chars} > $MAX_CHARS")
        if (stats.tokens > MAX_TOKENS) pushErr(errors, "too_many_tokens", "$", "total tokens ${stats.tokens} > $MAX_TOKENS")
        if (stats.bytes > MAX_BYTES) pushErr(errors, "too_many_bytes", "$", "canonical JSON ${stats.bytes} B > $MAX_BYTES B")
    }

    // ---------------------------------------------------------------- canonical JSON (JS JSON.stringify order)

    /** Canonical normalized JSON — fixed key order, identical to what `ui_slot.mjs` stringifies for its budget. */
    fun canonicalJson(doc: Doc): String {
        val sb = StringBuilder()
        sb.append("{\"schema\":\"").append(escapeJson(doc.schema)).append("\",\"screen\":\"").append(escapeJson(doc.screen)).append('"')
        if (doc.title != null) sb.append(",\"title\":\"").append(escapeJson(doc.title)).append('"')
        sb.append(",\"revision\":").append(doc.revision)
        sb.append(",\"slots\":[")
        doc.slots.forEachIndexed { i, slot ->
            if (i > 0) sb.append(',')
            appendSlotJson(sb, slot)
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun slotToJson(slot: Slot): LinkedHashMap<String, Json> {
        val m = LinkedHashMap<String, Json>()
        fun s(v: String) = Json.Str(v)
        when (slot) {
            is Slot.Hint -> {
                m["id"] = s(slot.id); m["type"] = s("hint"); m["text"] = s(slot.text); m["tone"] = s(slot.tone)
            }
            is Slot.BadgeRow -> {
                m["id"] = s(slot.id); m["type"] = s("badge_row")
                m["badges"] = Json.Arr(slot.badges.map { b ->
                    val bm = LinkedHashMap<String, Json>()
                    bm["text"] = s(b.text); bm["tone"] = s(b.tone)
                    Json.Obj(bm)
                })
            }
            is Slot.Card -> {
                m["id"] = s(slot.id); m["type"] = s("card")
                if (slot.title != null) m["title"] = s(slot.title)
                if (slot.body != null) m["body"] = s(slot.body)
                if (slot.footer != null) m["footer"] = s(slot.footer)
                m["tone"] = s(slot.tone)
                if (slot.maxLines != null) m["maxLines"] = Json.Num(slot.maxLines.toDouble(), slot.maxLines.toLong())
            }
            is Slot.ActionButton -> {
                m["id"] = s(slot.id); m["type"] = s("action_button"); m["label"] = s(slot.label)
                m["action"] = s(slot.action); m["enabled"] = Json.Bool(slot.enabled); m["tone"] = s(slot.tone)
            }
        }
        return m
    }

    private fun appendSlotJson(sb: StringBuilder, slot: Slot) {
        val m = slotToJson(slot)
        sb.append('{')
        var first = true
        for ((k, v) in m) {
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(escapeJson(k)).append("\":")
            appendJson(sb, v)
        }
        sb.append('}')
    }

    private fun appendJson(sb: StringBuilder, v: Json) {
        when (v) {
            is Json.Null -> sb.append("null")
            is Json.Bool -> sb.append(if (v.value) "true" else "false")
            is Json.Num -> {
                if (v.whole != null) sb.append(v.whole) else sb.append(v.value)
            }
            is Json.Str -> sb.append('"').append(escapeJson(v.value)).append('"')
            is Json.Arr -> {
                sb.append('[')
                v.items.forEachIndexed { i, item -> if (i > 0) sb.append(','); appendJson(sb, item) }
                sb.append(']')
            }
            is Json.Obj -> {
                sb.append('{')
                var first = true
                for ((k, value) in v.fields) {
                    if (!first) sb.append(',')
                    first = false
                    sb.append('"').append(escapeJson(k)).append("\":")
                    appendJson(sb, value)
                }
                sb.append('}')
            }
        }
    }

    /** JSON.stringify string escaping: `"`, `\`, control characters (< 0x20); non-ASCII stays raw UTF-8. */
    private fun escapeJson(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else sb.append(ch)
            }
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------- strict JSON parser (RFC 8259)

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
                val l = literal.toLongOrNull()
                if (l != null) return Json.Num(l.toDouble(), l)
            }
            val d = literal.toDoubleOrNull() ?: fail()
            val whole: Long? = if (d.isFinite() && d == Math.floor(d) && Math.abs(d) <= 9_007_199_254_740_992.0) d.toLong() else null
            return Json.Num(d, whole)
        }
    }
}
