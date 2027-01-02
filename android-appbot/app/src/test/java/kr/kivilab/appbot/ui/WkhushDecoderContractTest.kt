package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Host-owned contract: package/config names, UI text rule, strict JSON and `decoder_status`. */
class WkhushDecoderContractTest {
    private fun refusal(code: String, block: () -> Unit) {
        try {
            block()
        } catch (e: WkhushDecoderContract.Refusal) {
            assertEquals(code, e.code)
            assertEquals("the refusal message is the fixed code only", code, e.message)
            return
        }
        throw AssertionError("expected refusal $code")
    }

    @Test fun abiNamesAndLimitsAreFixed() {
        assertEquals("wkhush-decoder-abi/1", WkhushDecoderContract.ABI_SCHEMA)
        assertEquals(1, WkhushDecoderContract.ABI_VERSION)
        assertEquals("wkhush_only_text_v1", WkhushDecoderContract.UI_SCHEMA)
        assertEquals("wkhush-decoder-status/1", WkhushDecoderContract.STATUS_SCHEMA)
    }

    @Test fun strictJsonRefusesDuplicateKeysNonFiniteAndTrailingContent() {
        val ok = WkhushStrictJson.parseObject("""{"b":1,"a":["가",null,true,2.5]}""".toByteArray(), "bad")
        assertEquals(listOf("b", "a"), ok.keys.toList())
        assertEquals(1L, ok["b"])
        // Canonical form sorts object keys and keeps non-ASCII raw.
        assertEquals("""{"a":["가",null,true,2.5],"b":1}""",
            String(WkhushStrictJson.canonical(ok), Charsets.UTF_8))
        refusal("bad") { WkhushStrictJson.parseObject("""{"a":1,"a":2}""".toByteArray(), "bad") }
        refusal("bad") { WkhushStrictJson.parseObject("""{"a":1} x""".toByteArray(), "bad") }
        refusal("bad") { WkhushStrictJson.parseObject("""{"a":NaN}""".toByteArray(), "bad") }
        refusal("bad") { WkhushStrictJson.parseObject("""{"a":1e999}""".toByteArray(), "bad") }
        refusal("bad") { WkhushStrictJson.parseObject("""[1,2]""".toByteArray(), "bad") }
        refusal("bad") { WkhushStrictJson.parseObject(byteArrayOf(0x7B, 0x22, 0xFF.toByte(), 0x22, 0x3A, 0x31, 0x7D), "bad") }
        // An escaped key decodes to the same key as a raw one: a duplicate after decoding is refused.
        refusal("bad") { WkhushStrictJson.parseObject("""{"a":1,"\u0061":2}""".toByteArray(), "bad") }
        // Surrogate escapes are refused (strict Unicode scalars only).
        refusal("bad") { WkhushStrictJson.parseObject("""{"a":"\ud800"}""".toByteArray(), "bad") }
    }

    @Test fun canonicalFloatStyleMatchesPythonJsonDumps() {
        fun canon(v: Double) = String(WkhushStrictJson.canonical(linkedMapOf("x" to v)), Charsets.UTF_8)
        assertEquals("{\"x\":0.5}", canon(0.5))
        assertEquals("{\"x\":0.001}", canon(0.001))
        assertEquals("{\"x\":0.0001}", canon(0.0001))
        assertEquals("{\"x\":1e-05}", canon(0.00001))
        assertEquals("{\"x\":1e-07}", canon(0.0000001))
        assertEquals("{\"x\":100.0}", canon(100.0))
        assertEquals("{\"x\":1e+16}", canon(1e16))
        assertEquals("{\"x\":1.5e+20}", canon(1.5e20))
    }

    @Test fun closedConfigParsesRefusesAndEncodesTheNativeLine() {
        val defaults = WkhushDecoderContract.parseConfig(emptyMap())
        assertEquals("drop7", defaults.codec)
        assertEquals(4000, defaults.orthoLambdaBp)
        assertEquals(0, defaults.lengthLambdaBp)
        assertEquals("blank", defaults.tiePolicy)
        assertTrue(defaults.exact)
        val human = WkhushDecoderContract.parseConfig(mapOf(
            "codec" to "base15", "ortho_lambda_bp" to 0L, "length_lambda_bp" to 12000L))
        assertEquals("base15", human.codec)
        assertEquals(0, human.orthoLambdaBp)
        assertEquals(12000, human.lengthLambdaBp)
        val line = human.canonicalLine()
        assertTrue(line.startsWith("codec=base15;ortho_lambda_bp=0;length_lambda_bp=12000;"))
        assertTrue(line.contains(";reject_distance_norm=none;"))
        assertTrue(human.copy(rejectDistanceNorm = 0.5).canonicalLine().contains("reject_distance_norm=0.5"))
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("unknown" to 1L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("codec" to "top3")) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("ortho_lambda_bp" to 10001L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("length_lambda_bp" to 40001L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("top_k" to 0L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("exact" to "yes")) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("reject_distance_norm" to 101.0)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("reject_distance_norm" to Double.NaN)) }
        assertEquals(0.5, WkhushDecoderContract.parseConfig(mapOf("reject_distance_norm" to 0.5)).rejectDistanceNorm!!, 0.0)
    }

    @Test fun uiChannelAcceptsOnlyHangulSyllables() {
        val c = WkhushDecoderContract
        assertTrue(c.isUiText(""))
        assertTrue(c.isUiText("가나다"))
        assertFalse(c.isUiText("가 나"))
        assertFalse(c.isUiText("가a"))
        assertFalse(c.isUiText("가\n"))
        assertFalse(c.isUiText("annot_note"))
        assertFalse(c.isUiText("ㄱ"))
        assertFalse(c.isUiText("가".repeat(4097)))
        assertNull(c.uiTextOrNull("abc"))
        val payload = c.uiPayload("가나")
        assertEquals(setOf("schema", "text"), payload.keys().asSequence().toSet())
        assertEquals("wkhush_only_text_v1", payload.getString("schema"))
        assertEquals("가나", payload.getString("text"))
        refusal("ui_text_rejected") { c.uiPayload("가 external_asr_perf") }
        assertTrue(c.isOrthoWord("01010"))
        assertFalse(c.isOrthoWord("0101"))
        assertFalse(c.isOrthoWord("01234"))
    }

    @Test fun decoderStatusSeparatesFinalAndPreviewCounters() {
        WkhushDecoderStatus.reset()
        try {
            val idle = WkhushDecoderStatus.json()
            assertEquals("wkhush-decoder-status/1", idle.getString("schema"))
            assertEquals("not_started", idle.getString("state"))
            assertTrue(idle.isNull("package_version"))
            assertTrue(idle.isNull("last_error"))
            WkhushDecoderStatus.recordPreview(decoded = 4)
            WkhushDecoderStatus.recordPreview(decoded = 4)
            WkhushDecoderStatus.recordFinal(decoded = 2, blank = 1, tied = 1, exact = 1)
            WkhushDecoderStatus.publish(WkhushDecoderStatus.Snapshot(
                state = "active", packageVersion = 3, labels = 8, refs = 40, codec = "base15",
                orthoLambdaBp = 0, lengthLambdaBp = 12000))
            val active = WkhushDecoderStatus.json()
            assertEquals("active", active.getString("state"))
            assertEquals(3, active.getInt("package_version"))
            assertEquals(8, active.getInt("labels"))
            assertEquals(40, active.getInt("refs"))
            val counters = active.getJSONObject("counters")
            // Final decode counters move once per archived sentence only.
            assertEquals(2L, counters.getLong("wkhush_decoded_syllables"))
            assertEquals(1L, counters.getLong("wkhush_blank_spans"))
            assertEquals(1L, counters.getLong("wkhush_tied_spans"))
            assertEquals(1L, counters.getLong("wkhush_exact_spans"))
            // Preview re-reads are counted apart, never folded into the sentence count.
            assertEquals(8L, counters.getLong("preview_decoded_syllables"))
            assertFalse(active.toString().contains("\"text\""))
        } finally {
            WkhushDecoderStatus.reset()
        }
    }
}
