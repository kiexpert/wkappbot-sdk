package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** ui.render/v1 Kotlin host (UiSlotHost.kt) contract tests — mirrors experiments/wk-ui-slot/test_ui_slot.mjs. */
class UiSlotHostTest {
    private fun sampleJson(): String = File("../../experiments/wk-ui-slot/samples/wkhush_home.json").readText(Charsets.UTF_8)

    private fun sampleDoc(): UiSlotHost.Doc {
        val v = UiSlotHost.validateJson(sampleJson())
        assertTrue(v.errors.toString(), v.ok)
        return v.doc!!
    }

    private fun codes(v: UiSlotHost.Validation): List<String> = v.errors.map { it.code }

    private fun doc(vararg slots: String, revision: Int = 1): String {
        val body = slots.joinToString(",")
        return """{"schema":"ui.render/v1","screen":"wkhush_home","revision":$revision,"slots":[$body]}"""
    }

    /** JSON-escape a Kotlin string so control characters travel as `\uXXXX` (raw control chars are invalid JSON). */
    private fun esc(s: String): String = buildString {
        for (ch in s) when {
            ch == '"' -> append("\\\"")
            ch == '\\' -> append("\\\\")
            ch.code < 0x20 || ch.code == 0x7f || (ch.code in 0x80..0x9f) ->
                append("\\u").append(ch.code.toString(16).padStart(4, '0'))
            else -> append(ch)
        }
    }

    private fun hint(id: String = "s.hint", text: String = "안내", tone: String = "neutral") =
        """{"id":"$id","type":"hint","text":"${esc(text)}","tone":"$tone"}"""

    private fun action(id: String = "s.btn", label: String = "보내기", action: String = "wkhush.send", extra: String = "") =
        """{"id":"$id","type":"action_button","label":"$label","action":"$action"$extra}"""

    // 1
    @Test fun sampleDocumentPassesWithTheSameStatsAsTheNodeContract() {
        val v = UiSlotHost.validateJson(sampleJson())
        assertTrue(v.errors.toString(), v.ok)
        assertTrue(v.warnings.isEmpty())
        val d = v.doc!!
        assertEquals("ui.render/v1", d.schema)
        assertEquals("wkhush_home", d.screen)
        assertEquals("속삭속기", d.title)
        assertEquals(7L, d.revision)
        assertEquals(6, d.slots.size)
        assertEquals(listOf("hint", "badge_row", "card", "action_button", "action_button", "action_button"),
            d.slots.map {
                when (it) {
                    is UiSlotHost.Slot.Hint -> "hint"
                    is UiSlotHost.Slot.BadgeRow -> "badge_row"
                    is UiSlotHost.Slot.Card -> "card"
                    is UiSlotHost.Slot.ActionButton -> "action_button"
                }
            })
        assertEquals(UiSlotHost.Stats(slots = 6, chars = 98, tokens = 31, bytes = 1022), v.stats)
        val badge = d.slots[1] as UiSlotHost.Slot.BadgeRow
        assertEquals("트랙 1 · 큐 0ms · 드롭 0 · 무음 0 · RTF 1.40 · 교정 1.2s",
            badge.badges.joinToString(" · ") { it.text })
        assertEquals(listOf("neutral", "neutral", "ok", "neutral", "info", "warn"), badge.badges.map { it.tone })
        val card = d.slots[2] as UiSlotHost.Slot.Card
        assertEquals("최근 확정 문장", card.title)
        assertEquals("확정된 문장이 여기에 표시돼요", card.body)
        assertEquals("info", card.tone)
        assertEquals(3, card.maxLines)
        val buttons = d.slots.filterIsInstance<UiSlotHost.Slot.ActionButton>()
        assertEquals(listOf("wkhush.send", "wkhush.stop", "wkhush.records"), buttons.map { it.action })
        assertEquals(listOf("info", "danger", "neutral"), buttons.map { it.tone })
        assertTrue(buttons.all { it.enabled })
    }

    // 2
    @Test fun fourSlotTypesNormalizeWithDefaultsAndCanonicalKeyOrder() {
        val json = doc(
            hint(),
            """{"id":"s.badges","type":"badge_row","badges":[{"text":"트랙 1"},{"text":"드롭 0","tone":"ok"}]}""",
            """{"id":"s.card","type":"card","title":"제목","body":"본문\n둘째 줄","footer":"바닥","maxLines":2}""",
            action(),
            revision = 3,
        )
        val v = UiSlotHost.validateJson(json)
        assertTrue(v.errors.toString(), v.ok)
        val d = v.doc!!
        assertEquals(3L, d.revision)
        assertEquals(UiSlotHost.Slot.Hint("s.hint", "안내", "neutral"), d.slots[0])
        assertEquals(UiSlotHost.Slot.BadgeRow("s.badges", listOf(
            UiSlotHost.Badge("트랙 1", "neutral"), UiSlotHost.Badge("드롭 0", "ok"))), d.slots[1])
        assertEquals(UiSlotHost.Slot.Card("s.card", "제목", "본문\n둘째 줄", "바닥", "neutral", 2), d.slots[2])
        assertEquals(UiSlotHost.Slot.ActionButton("s.btn", "보내기", "wkhush.send", true, "neutral"), d.slots[3])
        assertEquals("""{"schema":"ui.render/v1","screen":"wkhush_home","revision":3,"slots":[""" +
            """{"id":"s.hint","type":"hint","text":"안내","tone":"neutral"},""" +
            """{"id":"s.badges","type":"badge_row","badges":[{"text":"트랙 1","tone":"neutral"},{"text":"드롭 0","tone":"ok"}]},""" +
            """{"id":"s.card","type":"card","title":"제목","body":"본문\n둘째 줄","footer":"바닥","tone":"neutral","maxLines":2},""" +
            """{"id":"s.btn","type":"action_button","label":"보내기","action":"wkhush.send","enabled":true,"tone":"neutral"}]}""",
            UiSlotHost.canonicalJson(d))
    }

    // 3
    @Test fun unknownFieldsAreIgnoredForwardCompatibleAndStripped() {
        val json = """{"schema":"ui.render/v1","screen":"wkhush_home","revision":1,"futureTop":42,""" +
            """"slots":[{"id":"s.hint","type":"hint","text":"안내","tone":"ok","futureSlot":"x"},""" +
            """{"id":"s.badges","type":"badge_row","badges":[{"text":"배지","tone":"info","futureBadge":true}]}]}"""
        val v = UiSlotHost.validateJson(json)
        assertTrue(v.errors.toString(), v.ok)
        assertTrue(v.warnings.all { it.code == "unknown_field" })
        assertEquals(setOf("futureTop", "futureSlot", "futureBadge"),
            v.warnings.filter { it.code == "unknown_field" }.map { it.path.split('.').last() }.toSet())
        val canonical = UiSlotHost.canonicalJson(v.doc!!)
        assertFalse(canonical.contains("future"))
        assertEquals("""{"schema":"ui.render/v1","screen":"wkhush_home","revision":1,"slots":[""" +
            """{"id":"s.hint","type":"hint","text":"안내","tone":"ok"},""" +
            """{"id":"s.badges","type":"badge_row","badges":[{"text":"배지","tone":"info"}]}]}""", canonical)
    }

    // 4
    @Test fun unknownSlotTypeIsRejected() {
        val v = UiSlotHost.validateJson(doc("""{"id":"s.x","type":"webview","text":"x"}"""))
        assertFalse(v.ok)
        assertNull(v.doc)
        assertTrue("unknown_type" in codes(v))
        assertEquals("$.slots[0].type", v.errors.first { it.code == "unknown_type" }.path)
    }

    // 5
    @Test fun angleBracketsAreRejected() {
        for (bad in listOf("<b>hi</b>", "a > b", "<script>")) {
            val v = UiSlotHost.validateJson(doc(hint(text = bad)))
            assertFalse(bad, v.ok)
            assertTrue(bad, "html_char" in codes(v))
        }
    }

    // 6
    @Test fun dangerousScriptUrlAndEventHandlerTextIsRejected() {
        for (bad in listOf("javascript:alert(1)", "JavaScript :x", "data:text/html,<x>", "vbscript:msgbox",
            "onclick=alert(1)", "onmouseover = x")) {
            val v = UiSlotHost.validateJson(doc(hint(text = bad)))
            assertFalse(bad, v.ok)
            assertTrue(bad + " -> " + codes(v), "dangerous_text" in codes(v))
        }
    }

    // 7
    @Test fun controlCharactersAreRejected() {
        for (bad in listOf("a\u0000b", "a\u0007b", "a\u007fb", "a\u0085b", "a\u2028b")) {
            val v = UiSlotHost.validateJson(doc(hint(text = bad)))
            assertFalse(v.ok)
            assertTrue("control_char" in codes(v))
        }
        // card.body allows JSON \n only, and rejects the rest
        val nl = "\\n" // JSON escape for newline inside the raw document text
        val ok = UiSlotHost.validateJson(doc("""{"id":"s.card","type":"card","body":"1행${nl}2행"}"""))
        assertTrue(ok.errors.toString(), ok.ok)
        assertEquals("1행\n2행", (ok.doc!!.slots.single() as UiSlotHost.Slot.Card).body)
        val esc7 = "\\u0007" // a JSON escape for U+0007 (raw control chars inside JSON strings fail parsing)
        val bad = UiSlotHost.validateJson(doc("""{"id":"s.card","type":"card","body":"1행$esc7"}"""))
        assertTrue("control_char" in codes(bad))
        val tooManyLines = UiSlotHost.validateJson(doc("""{"id":"s.card","type":"card","body":"1${nl}2${nl}3${nl}4${nl}5"}"""))
        assertTrue("too_many_lines" in codes(tooManyLines))
        val allowed5 = UiSlotHost.validateJson(doc("""{"id":"s.card","type":"card","body":"1${nl}2${nl}3${nl}4${nl}5","maxLines":5}"""))
        assertTrue(allowed5.errors.toString(), allowed5.ok)
    }

    // 8
    @Test fun bidiAndZeroWidthOverridesAreRejected() {
        for (bad in listOf("a\u202Eb", "a\u2066b", "a\u200Fb", "a\uFEFFb", "a\u200Eb")) {
            val v = UiSlotHost.validateJson(doc(hint(text = bad)))
            assertFalse(v.ok)
            assertTrue("bidi_char" in codes(v))
        }
    }

    // 9
    @Test fun unknownActionIsRejectedOrClampedToDisabledNoop() {
        val bad = UiSlotHost.validateJson(doc(action(action = "wkhush.evil")))
        assertFalse(bad.ok)
        assertTrue("unknown_action" in codes(bad))

        val clamped = UiSlotHost.validateJson(doc(action(action = "wkhush.evil")), UiSlotHost.Options(clampUnknownAction = true))
        assertTrue(clamped.errors.toString(), clamped.ok)
        val btn = clamped.doc!!.slots.single() as UiSlotHost.Slot.ActionButton
        assertEquals("noop", btn.action)
        assertFalse(btn.enabled)
        assertTrue(clamped.warnings.any { it.code == "unknown_action_clamped" })

        val missing = UiSlotHost.validateJson(doc("""{"id":"s.btn","type":"action_button","label":"x"}"""))
        assertTrue("missing_field" in codes(missing))
    }

    // 10
    @Test fun onlyFiveToneTokensAreAllowed() {
        for (tone in UiSlotHost.TONES) {
            val v = UiSlotHost.validateJson(doc(hint(tone = tone)))
            assertTrue(tone, v.ok)
            assertEquals(tone, (v.doc!!.slots.single() as UiSlotHost.Slot.Hint).tone)
        }
        for (bad in listOf("#ff0000", "rgb(255,0,0)", "url(x)", "red", "Info")) {
            val v = UiSlotHost.validateJson(doc(hint(tone = bad)))
            assertFalse(bad, v.ok)
            assertTrue(bad, "bad_color" in codes(v))
        }
    }

    // 11
    @Test fun lengthCountsCodePointsAndEnforcesFieldLimits() {
        val emoji160 = "🤫".repeat(160)
        val ok = UiSlotHost.validateJson(doc(hint(text = emoji160)))
        assertTrue(ok.errors.toString(), ok.ok)
        assertEquals(160, ok.stats.chars)
        val tooLong = UiSlotHost.validateJson(doc(hint(text = "🤫".repeat(161))))
        assertTrue("too_long" in codes(tooLong))
        val empty = UiSlotHost.validateJson(doc(hint(text = "")))
        assertTrue("too_short" in codes(empty))
        // badge 48 / action label 24 / card title 80 / card body 320
        assertTrue("too_long" in codes(UiSlotHost.validateJson(doc(
            """{"id":"s.b","type":"badge_row","badges":[{"text":"${"가".repeat(49)}"}]}"""))))
        assertTrue("too_long" in codes(UiSlotHost.validateJson(doc(action(label = "가".repeat(25))))))
        assertTrue("too_long" in codes(UiSlotHost.validateJson(doc(
            """{"id":"s.c","type":"card","title":"${"가".repeat(81)}"}"""))))
        assertTrue("too_long" in codes(UiSlotHost.validateJson(doc(
            """{"id":"s.c","type":"card","body":"${"가".repeat(321)}"}"""))))
        assertTrue("too_short" in codes(UiSlotHost.validateJson(doc(
            """{"id":"s.b","type":"badge_row","badges":[]}"""))))
        assertTrue("too_many" in codes(UiSlotHost.validateJson(doc(
            """{"id":"s.b","type":"badge_row","badges":[${(1..9).joinToString(",") { """{"text":"b$it"}""" }}]}"""))))
        assertTrue("missing_field" in codes(UiSlotHost.validateJson(doc(
            """{"id":"s.c","type":"card","footer":"only footer"}"""))))
        assertTrue("bad_int" in codes(UiSlotHost.validateJson(doc(
            """{"id":"s.c","type":"card","body":"x","maxLines":7}"""))))
        assertTrue("bad_id" in codes(UiSlotHost.validateJson(doc(hint(id = "Bad ID")))))
        assertTrue("duplicate_id" in codes(UiSlotHost.validateJson(doc(hint(), hint()))))
    }

    // 12
    @Test fun documentBudgetsCapSlotsActionsCharsTokensAndBytes() {
        val slots65 = (1..65).joinToString(",") { """{"id":"s.h$it","type":"hint","text":"x"}""" }
        assertTrue("too_many_slots" in codes(UiSlotHost.validateJson(
            """{"schema":"ui.render/v1","screen":"wkhush_home","slots":[$slots65]}""")))
        val actions9 = (1..9).joinToString(",") { action(id = "s.a$it") }
        assertTrue("too_many_actions" in codes(UiSlotHost.validateJson(
            """{"schema":"ui.render/v1","screen":"wkhush_home","slots":[$actions9]}""")))
        // chars > 1024: 8 hints of 140 chars = 1120
        val manyChars = (1..8).joinToString(",") { hint(id = "s.h$it", text = "가".repeat(140)) }
        assertTrue("too_many_chars" in codes(UiSlotHost.validateJson(
            """{"schema":"ui.render/v1","screen":"wkhush_home","slots":[$manyChars]}""")))
        // tokens > 256: "a b c d e f g h" = 8 tokens per 15 chars; 33 slots x 8 = 264 tokens (chars 495)
        val manyTokens = (1..33).joinToString(",") { hint(id = "s.t$it", text = "a b c d e f g h") }
        assertTrue("too_many_tokens" in codes(UiSlotHost.validateJson(
            """{"schema":"ui.render/v1","screen":"wkhush_home","slots":[$manyTokens]}""")))
        // bytes > 8192 with chars under budget: 64 slots with 64-char ids and short text
        val idPrefix = "a" + "b".repeat(61)
        val manyBytes = (1..64).joinToString(",") { i ->
            val longId = idPrefix + i.toString().padStart(2, '0')
            """{"id":"$longId","type":"hint","text":"xxxxxxxxxxxxxxx"}"""
        }
        val budget = UiSlotHost.validateJson(
            """{"schema":"ui.render/v1","screen":"wkhush_home","slots":[$manyBytes]}""")
        assertFalse(budget.ok)
        assertTrue(budget.stats.bytes > UiSlotHost.MAX_BYTES)
        assertTrue("too_many_bytes" in codes(budget))
        assertTrue(budget.stats.chars <= UiSlotHost.MAX_CHARS)
    }

    // 13
    @Test fun patchAppliesReplaceUpdateInsertRemovePerSlotId() {
        val prev = sampleDoc()
        val patch = """{"schema":"ui.render/v1","screen":"wkhush_home","revision":8,"ops":[""" +
            """{"op":"replace","id":"wkhush.badge","slot":{"id":"wkhush.badge","type":"badge_row","badges":[{"text":"트랙 2 · 큐 12ms","tone":"info"}]}},""" +
            """{"op":"update","id":"wkhush.action.send","fields":{"label":"멈춤","enabled":false}},""" +
            """{"op":"insert","after":"wkhush.hint","slot":{"id":"wkhush.extra","type":"hint","text":"추가 안내"}},""" +
            """{"op":"remove","id":"wkhush.action.stop"}]}"""
        val r = UiSlotHost.applyPatch(prev, patch)
        assertTrue(r.errors.toString(), r.ok)
        val d = r.doc!!
        assertEquals(8L, r.revision)
        assertEquals(8L, d.revision)
        assertEquals(listOf("wkhush.hint", "wkhush.extra", "wkhush.badge", "wkhush.last_final",
            "wkhush.action.send", "wkhush.action.records"), d.slots.map { it.id })
        assertEquals(listOf("wkhush.badge", "wkhush.action.send", "wkhush.extra", "wkhush.action.stop"), r.changed)
        assertEquals("추가 안내", (d.slots[1] as UiSlotHost.Slot.Hint).text)
        val send = d.slots[4] as UiSlotHost.Slot.ActionButton
        assertEquals("멈춤", send.label)
        assertFalse(send.enabled)
        // untouched slots keep their exact previous instance (no full rebuild)
        assertSame(prev.slots[0], d.slots[0]) // wkhush.hint
        assertSame(prev.slots[2], d.slots[3]) // wkhush.last_final
        assertSame(prev.slots[5], d.slots[5]) // wkhush.action.records
        // previous document is immutable
        assertEquals(6, prev.slots.size)
        assertEquals(7L, prev.revision)
    }

    // 14
    @Test fun patchRejectsStaleRevisionScreenMismatchAndBadSchema() {
        val prev = sampleDoc()
        val stale = UiSlotHost.applyPatch(prev,
            """{"schema":"ui.render/v1","screen":"wkhush_home","revision":7,"ops":[{"op":"remove","id":"wkhush.hint"}]}""")
        assertFalse(stale.ok)
        assertNull(stale.doc)
        assertTrue("stale_revision" in stale.errors.map { it.code })
        assertEquals(emptyList<String>(), stale.changed)
        assertNull(stale.revision)

        val wrongScreen = UiSlotHost.applyPatch(prev,
            """{"schema":"ui.render/v1","screen":"other_screen","revision":8,"ops":[{"op":"remove","id":"wkhush.hint"}]}""")
        assertTrue("screen_mismatch" in wrongScreen.errors.map { it.code })

        val wrongSchema = UiSlotHost.applyPatch(prev,
            """{"schema":"ui.render/v2","screen":"wkhush_home","revision":8,"ops":[{"op":"remove","id":"wkhush.hint"}]}""")
        assertTrue("bad_schema" in wrongSchema.errors.map { it.code })
    }

    // 15
    @Test fun patchIsAtomicAndForbidsTypeIdChangeDuplicateAndBadOps() {
        val prev = sampleDoc()
        val atomic = UiSlotHost.applyPatch(prev,
            """{"schema":"ui.render/v1","screen":"wkhush_home","revision":8,"ops":[""" +
                """{"op":"remove","id":"wkhush.action.stop"},""" +
                """{"op":"remove","id":"does.not.exist"}]}""")
        assertFalse(atomic.ok)
        assertNull(atomic.doc)
        assertTrue("missing_slot" in atomic.errors.map { it.code })
        assertEquals(6, prev.slots.size)

        val typeChange = UiSlotHost.applyPatch(prev,
            """{"schema":"ui.render/v1","screen":"wkhush_home","revision":8,"ops":[""" +
                """{"op":"update","id":"wkhush.hint","fields":{"type":"card"}}]}""")
        assertTrue("type_change_forbidden" in typeChange.errors.map { it.code })

        val idChange = UiSlotHost.applyPatch(prev,
            """{"schema":"ui.render/v1","screen":"wkhush_home","revision":8,"ops":[""" +
                """{"op":"update","id":"wkhush.hint","fields":{"id":"wkhush.other"}}]}""")
        assertTrue("id_change_forbidden" in idChange.errors.map { it.code })

        val dup = UiSlotHost.applyPatch(prev,
            """{"schema":"ui.render/v1","screen":"wkhush_home","revision":8,"ops":[""" +
                """{"op":"insert","slot":{"id":"wkhush.hint","type":"hint","text":"dup"}}]}""")
        assertTrue("duplicate_id" in dup.errors.map { it.code })

        val mismatch = UiSlotHost.applyPatch(prev,
            """{"schema":"ui.render/v1","screen":"wkhush_home","revision":8,"ops":[""" +
                """{"op":"replace","id":"wkhush.hint","slot":{"id":"wkhush.other","type":"hint","text":"x"}}]}""")
        assertTrue("id_mismatch" in mismatch.errors.map { it.code })

        val badOp = UiSlotHost.applyPatch(prev,
            """{"schema":"ui.render/v1","screen":"wkhush_home","revision":8,"ops":[{"op":"move","id":"wkhush.hint"}]}""")
        assertTrue("unknown_op" in badOp.errors.map { it.code })

        val bothAnchors = UiSlotHost.applyPatch(prev,
            """{"schema":"ui.render/v1","screen":"wkhush_home","revision":8,"ops":[""" +
                """{"op":"insert","after":"wkhush.hint","before":"wkhush.badge","slot":{"id":"wkhush.extra","type":"hint","text":"x"}}]}""")
        assertTrue("bad_patch" in bothAnchors.errors.map { it.code })

        val badOpCount = UiSlotHost.applyPatch(prev,
            """{"schema":"ui.render/v1","screen":"wkhush_home","revision":8,"ops":[${(1..33).joinToString(",") { """{"op":"remove","id":"wkhush.hint"}""" }}]}""")
        assertTrue("too_many_ops" in badOpCount.errors.map { it.code })

        val badFieldInUpdate = UiSlotHost.applyPatch(prev,
            """{"schema":"ui.render/v1","screen":"wkhush_home","revision":8,"ops":[""" +
                """{"op":"update","id":"wkhush.hint","fields":{"text":"<b>x</b>"}}]}""")
        assertTrue("html_char" in badFieldInUpdate.errors.map { it.code })
    }

    // 16
    @Test fun patchAcceptsValidationResultForwardFieldsAndRevalidatesBudget() {
        val prev = sampleDoc()
        // unknown patch/op/field keys are ignored with warnings, not errors
        val forward = UiSlotHost.applyPatch(prev,
            """{"schema":"ui.render/v1","screen":"wkhush_home","revision":9,"futurePatch":1,"ops":[""" +
                """{"op":"update","id":"wkhush.hint","fields":{"text":"새 안내","futureField":"ignored"}}]}""")
        assertTrue(forward.errors.toString(), forward.ok)
        assertTrue(forward.warnings.any { it.code == "unknown_field" })
        assertEquals("새 안내", (forward.doc!!.slots[0] as UiSlotHost.Slot.Hint).text)
        assertFalse(UiSlotHost.canonicalJson(forward.doc!!).contains("future"))

        // patch result that would break the action count budget is rejected
        val tooMany = UiSlotHost.applyPatch(prev,
            """{"schema":"ui.render/v1","screen":"wkhush_home","revision":9,"ops":[""" +
                """{"op":"insert","slot":{"id":"a1","type":"action_button","label":"1","action":"noop"}},""" +
                """{"op":"insert","slot":{"id":"a2","type":"action_button","label":"2","action":"noop"}},""" +
                """{"op":"insert","slot":{"id":"a3","type":"action_button","label":"3","action":"noop"}},""" +
                """{"op":"insert","slot":{"id":"a4","type":"action_button","label":"4","action":"noop"}},""" +
                """{"op":"insert","slot":{"id":"a5","type":"action_button","label":"5","action":"noop"}},""" +
                """{"op":"insert","slot":{"id":"a6","type":"action_button","label":"6","action":"noop"}}]}""")
        assertFalse(tooMany.ok)
        assertTrue("too_many_actions" in tooMany.errors.map { it.code })

        val badPrev = prev.copy(screen = "Bad Screen")
        val invalidPrev = UiSlotHost.applyPatch(badPrev,
            """{"schema":"ui.render/v1","screen":"Bad Screen","revision":8,"ops":[{"op":"remove","id":"wkhush.hint"}]}""")
        assertTrue("invalid_prev" in invalidPrev.errors.map { it.code })
    }

    // 17
    @Test fun nonObjectOrMalformedDocumentsAreRejectedWithoutThrowing() {
        for (bad in listOf("[]", "null", "123", "\"text\"", "{", "", "{\"schema\":}", "{\"a\":1} trailing")) {
            val v = UiSlotHost.validateJson(bad)
            assertFalse(bad, v.ok)
            assertNull(v.doc)
            assertTrue(bad, "bad_type" in codes(v))
        }
        assertFalse(UiSlotHost.validateJson(null).ok)

        assertTrue("bad_schema" in codes(UiSlotHost.validateJson("""{"schema":"ui.render/v2","screen":"wkhush_home","slots":[]}""")))
        assertTrue("bad_screen" in codes(UiSlotHost.validateJson("""{"schema":"ui.render/v1","screen":"Bad-Screen","slots":[]}""")))
        assertTrue("bad_revision" in codes(UiSlotHost.validateJson("""{"schema":"ui.render/v1","screen":"wkhush_home","revision":-1,"slots":[]}""")))
        assertTrue("bad_revision" in codes(UiSlotHost.validateJson("""{"schema":"ui.render/v1","screen":"wkhush_home","revision":1.5,"slots":[]}""")))
        assertTrue("bad_type" in codes(UiSlotHost.validateJson("""{"schema":"ui.render/v1","screen":"wkhush_home","slots":{}}""")))
        assertTrue("bad_type" in codes(UiSlotHost.validateJson("""{"schema":"ui.render/v1","screen":"wkhush_home","slots":[{"id":"s.h","type":"hint","text":5}]}""")))
        assertTrue("bad_type" in codes(UiSlotHost.validateJson(doc(action(extra = ""","enabled":"yes"""")))))
        // empty slots array is valid
        val empty = UiSlotHost.validateJson("""{"schema":"ui.render/v1","screen":"wkhush_home","slots":[]}""")
        assertTrue(empty.errors.toString(), empty.ok)
        assertEquals(0, empty.doc!!.slots.size)
        assertEquals(0L, empty.doc!!.revision)
    }

    // 18
    @Test fun missingCorruptOrOversizedFileFallsBackQuietly() {
        assertNull(UiSlotHost.loadFromFile(null))
        val tmp = File(System.getProperty("java.io.tmpdir"), "ui-slot-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            assertNull(UiSlotHost.loadFromFile(File(tmp, "missing.json")))
            val corrupt = File(tmp, "corrupt.json").apply { writeText("{not json") }
            assertNull(UiSlotHost.loadFromFile(corrupt))
            val injection = File(tmp, "inject.json").apply {
                writeText("""{"schema":"ui.render/v1","screen":"wkhush_home","slots":[{"id":"s.hint","type":"hint","text":"<script>x</script>"}]}""")
            }
            assertNull(UiSlotHost.loadFromFile(injection))
            val oversized = File(tmp, "big.json").apply { writeText(" ".repeat(UiSlotHost.MAX_FILE_BYTES + 1)) }
            assertNull(UiSlotHost.loadFromFile(oversized))
            assertNull(UiSlotHost.loadFromFile(tmp)) // a directory, not a file

            val valid = File(tmp, "wkhush_home.json").apply { writeText(sampleJson()) }
            val doc = UiSlotHost.loadFromFile(valid)
            assertNotNull(doc)
            assertEquals(7L, doc!!.revision)
            assertEquals("속삭속기", doc.title)
        } finally {
            tmp.deleteRecursively()
        }
    }

    // the four rules of ui_slot.mjs added after the first port

    @Test fun unknownFieldsAreCappedAt32InADocumentAndInAPatch() {
        fun extra(n: Int) = (0 until n).joinToString("") { ""","x$it":$it""" }
        val plain = doc(hint())
        fun with(n: Int) = plain.dropLast(1) + extra(n) + "}"
        val ok = UiSlotHost.validateJson(with(32))
        assertTrue(ok.errors.toString(), ok.ok)
        assertEquals(32, ok.warnings.size)
        val over = UiSlotHost.validateJson(with(4000))
        assertFalse(over.ok)
        assertEquals(listOf("too_many_unknown_fields"), codes(over))
        assertEquals(32, over.warnings.size)
        val patch = """{"schema":"ui.render/v1","screen":"wkhush_home","revision":2,"ops":[{"op":"remove","id":"s.hint"}]${extra(33)}}"""
        val patched = UiSlotHost.applyPatch(UiSlotHost.validateJson(plain).doc!!, patch)
        assertTrue(patched.errors.toString(), patched.errors.any { it.code == "too_many_unknown_fields" })
    }

    @Test fun moreInvisibleCharactersAreRefused() {
        for (c in listOf('\u200b', '\u200c', '\u200d', '\u2060', '\u00ad', '\u061c'))
            assertTrue("U+" + c.code.toString(16), "bidi_char" in codes(UiSlotHost.validateJson(doc(hint(text = "a${c}b")))))
        assertTrue(UiSlotHost.validateJson(doc(hint(text = "속삭임 \ud83e\udd2b"))).ok)
    }

    @Test fun aDangerousWordSplitByInvisibleCharactersOrSpaceIsRefused() {
        val cases = listOf(hint(text = "java\u200bscript:alert(1)"), hint(text = "onerror\u200b=alert(1)"),
            """{"id":"s.card","type":"card","title":"t","body":"java\nscript:alert(1)","tone":"neutral"}""",
            """{"id":"s.card","type":"card","title":"t","body":"data:text/\nhtml,body","tone":"neutral"}""")
        for (slot in cases) assertTrue(slot, "dangerous_text" in codes(UiSlotHost.validateJson(doc(slot))))
    }

    @Test fun aLoneSurrogateIsRefused() {
        for (text in listOf("a\ud800b", "tail\udc00")) {
            val raw = """{"id":"s.hint","type":"hint","text":"${text.map { "\\u" + it.code.toString(16).padStart(4, '0') }.joinToString("")}","tone":"neutral"}"""
            assertTrue("lone_surrogate" in codes(UiSlotHost.validateJson(doc(raw))))
        }
    }
}
