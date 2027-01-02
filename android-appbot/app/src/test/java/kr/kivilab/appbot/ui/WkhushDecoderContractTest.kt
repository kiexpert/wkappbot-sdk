package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Host-owned contract of the pure-token wkhush syllable decoder (`wkhush-decoder-abi/1`). */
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
        assertEquals("WK15GAL1", WkhushDecoderContract.GALLERY_MAGIC)
        assertEquals(48, WkhushDecoderContract.DTW_FULL_PATH)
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
    }

    @Test fun fixedPointScoreMathMatchesTheAbiGoldens() {
        val c = WkhushDecoderContract
        assertEquals(0, c.orthoPenUnits(0, 4000))
        assertEquals(listOf(10, 19, 29, 38), (1..4).map { c.orthoPenUnits(it, 4000) })
        assertEquals(48, c.orthoPenUnits(2, 10000))
        assertEquals(96, c.orthoPenUnits(4, 10000))
        assertEquals(0, c.orthoPenUnits(4, 0))
        assertEquals(0, c.orthoPenUnits(1, -1))
        assertEquals(2, c.orthoPenaltyHalf(0x0A, 0x1A))  // coda mismatch
        assertEquals(1, c.orthoPenaltyHalf(0x02, 0x06))  // hell mismatch
        assertEquals(4, c.orthoPenaltyHalf(0x0A, 0x15))  // coda + hell + voice
        assertEquals(0, c.orthoPenaltyHalf(0xFF, 0x0A))  // absent = 0 penalty
        assertEquals(0L, c.roundHalfEvenDiv(1, 2))
        assertEquals(2L, c.roundHalfEvenDiv(3, 2))
        assertEquals(2L, c.roundHalfEvenDiv(5, 2))
        assertEquals(0L, c.roundHalfEvenDiv(-4, 2))
        assertEquals(5, c.parseOrtho("00101"))
        assertNull(c.parseOrtho(null))
        refusal("bad_ortho") { c.parseOrtho("0012") }
        // Candidate order: score_units ASC, then label UTF-8 byte order.
        assertTrue(c.candidateBefore(19, "가", 29, "가"))
        assertFalse(c.candidateBefore(19, "나", 19, "가"))
        assertTrue(c.candidateBefore(19, "가", 19, "나"))
    }

    @Test fun closedConfigParsesAndRefusesUnknownOrOutOfRange() {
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
    }

    @Test fun decoderStatusJsonIsDiagnosticOnlyAndCountsSpans() {
        WkhushDecoderStatus.reset()
        try {
            val idle = WkhushDecoderStatus.json()
            assertEquals("wkhush-decoder-status/1", idle.getString("schema"))
            assertEquals("not_started", idle.getString("state"))
            assertTrue(idle.isNull("package_version"))
            assertTrue(idle.isNull("last_error"))
            WkhushDecoderStatus.recordSpan(decoded = 2, blank = 1, tied = 1, exact = 1)
            WkhushDecoderStatus.publish(WkhushDecoderStatus.Snapshot(
                state = "active", packageVersion = 3, labels = 8, refs = 40, codec = "base15",
                orthoLambdaBp = 0, lengthLambdaBp = 12000))
            val active = WkhushDecoderStatus.json()
            assertEquals("active", active.getString("state"))
            assertEquals(3, active.getInt("package_version"))
            assertEquals(8, active.getInt("labels"))
            assertEquals(40, active.getInt("refs"))
            val counters = active.getJSONObject("counters")
            assertEquals(2L, counters.getLong("wkhush_decoded_syllables"))
            assertEquals(1L, counters.getLong("wkhush_blank_spans"))
            assertEquals(1L, counters.getLong("wkhush_tied_spans"))
            assertEquals(1L, counters.getLong("wkhush_exact_spans"))
            // Diagnostic only: no recognized text field anywhere in the status.
            assertFalse(active.toString().contains("\"text\""))
        } finally {
            WkhushDecoderStatus.reset()
        }
    }
}
