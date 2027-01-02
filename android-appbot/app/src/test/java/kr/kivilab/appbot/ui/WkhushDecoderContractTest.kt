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

    private val defaultLine = "codec=drop7;ortho_lambda_bp=4000;length_lambda_bp=0;top_k=5;" +
        "shortlist=24;shortlist_cap=192;tie_policy=blank;exact=1;exact_only=0;" +
        "reject_distance_norm=none;max_span_frames=128;orphan_policy=drop;min_orphan_frames=2"

    @Test fun abiNamesAndLimitsAreFixed() {
        assertEquals("wkhush-decoder-abi/1", WkhushDecoderContract.ABI_SCHEMA)
        assertEquals(1, WkhushDecoderContract.ABI_VERSION)
        assertEquals("wkhush_only_text_v1", WkhushDecoderContract.UI_SCHEMA)
        assertEquals("wkhush-decoder-status/1", WkhushDecoderContract.STATUS_SCHEMA)
        // Host caps match the native core engine limits (8 MiB gallery / 10 MiB package /
        // 262,144 references) so the real 5.24 MiB, 127,631-ref package is accepted.
        assertEquals(8 * 1024 * 1024, WkhushDecoderContract.MAX_GALLERY_BYTES)
        assertEquals(10 * 1024 * 1024, WkhushDecoderContract.MAX_PACKAGE_BYTES)
        assertEquals(262_144, WkhushDecoderContract.GALLERY_MAX_REFS)
        assertEquals(4096, WkhushDecoderContract.GALLERY_MAX_LABELS)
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

    @Test fun defaultConfigIsTheByteIdenticalLegacy13KeyLine() {
        val defaults = WkhushDecoderContract.parseConfig(emptyMap())
        assertEquals("drop7", defaults.codec)
        assertEquals(4000, defaults.orthoLambdaBp)
        assertEquals(0, defaults.lengthLambdaBp)
        assertEquals(5, defaults.topK)
        assertEquals(24, defaults.shortlist)
        assertEquals(192, defaults.shortlistCap)
        assertEquals("blank", defaults.tiePolicy)
        assertTrue(defaults.exact)
        assertFalse(defaults.exactOnly)
        assertNull(defaults.rejectDistanceNorm)
        assertEquals(128, defaults.maxSpanFrames)
        assertEquals("drop", defaults.orphanPolicy)
        assertEquals(2, defaults.minOrphanFrames)
        assertEquals(1, defaults.nnTopm)
        assertEquals(288.0, defaults.nnPadUnits, 0.0)
        // Default top-m keys are omitted: the line stays the legacy 13-key line byte for byte.
        assertEquals(defaultLine, defaults.canonicalLine())
        assertEquals(13, defaultLine.count { it == ';' } + 1)
        // Explicitly setting the defaults is the same line; only non-default values append keys.
        assertEquals(defaultLine, WkhushDecoderContract.parseConfig(linkedMapOf(
            "codec" to "drop7", "nn_topm" to 1L, "nn_pad_units" to 288.0,
        )).canonicalLine())
        assertEquals(defaultLine, WkhushDecoderContract.parseConfig(linkedMapOf(
            "nn_topm" to 1L, "nn_pad_units" to 288L,
        )).canonicalLine())
    }

    @Test fun additiveTopmConfigMatchesTheReferenceCanonicalLine() {
        // The real package shape: only the settings a package names; the rest take the defaults.
        val topm3 = WkhushDecoderContract.parseConfig(linkedMapOf(
            "codec" to "base15", "ortho_lambda_bp" to 0L, "length_lambda_bp" to 12000L,
            "nn_topm" to 3L, "nn_pad_units" to 288L,
        ))
        assertEquals(3, topm3.nnTopm)
        assertEquals(288.0, topm3.nnPadUnits, 0.0)
        val prefix = "codec=base15;ortho_lambda_bp=0;length_lambda_bp=12000;top_k=5;" +
            "shortlist=24;shortlist_cap=192;tie_policy=blank;exact=1;exact_only=0;" +
            "reject_distance_norm=none;max_span_frames=128;orphan_policy=drop;min_orphan_frames=2"
        assertEquals("$prefix;nn_topm=3;nn_pad_units=288.0", topm3.canonicalLine())
        // nn_topm 20 and 64 append the same two keys in the same fixed order.
        assertEquals("$prefix;nn_topm=20;nn_pad_units=288.0",
            topm3.copy(nnTopm = 20).canonicalLine())
        assertEquals("$prefix;nn_topm=64;nn_pad_units=288.0",
            topm3.copy(nnTopm = 64).canonicalLine())
        // Either key being non-default appends both, in the fixed order nn_topm then nn_pad_units.
        assertEquals("$defaultLine;nn_topm=1;nn_pad_units=100.5",
            WkhushDecoderContract.parseConfig(mapOf("nn_pad_units" to 100.5)).canonicalLine())
        assertEquals("$defaultLine;nn_topm=3;nn_pad_units=288.0",
            WkhushDecoderContract.parseConfig(mapOf("nn_topm" to 3L)).canonicalLine())
        assertEquals("$defaultLine;nn_topm=64;nn_pad_units=100.5",
            WkhushDecoderContract.parseConfig(linkedMapOf("nn_topm" to 64L, "nn_pad_units" to 100.5)).canonicalLine())
        // Python repr parity for floats; -0.0 normalizes to 0.0.
        assertEquals("$defaultLine;nn_topm=3;nn_pad_units=0.0",
            WkhushDecoderContract.parseConfig(linkedMapOf("nn_topm" to 3L, "nn_pad_units" to -0.0)).canonicalLine())
        assertEquals("$defaultLine;nn_topm=3;nn_pad_units=4800.0",
            WkhushDecoderContract.parseConfig(linkedMapOf("nn_topm" to 3L, "nn_pad_units" to 4800L)).canonicalLine())
        assertEquals("$defaultLine;nn_topm=3;nn_pad_units=1e-05",
            WkhushDecoderContract.parseConfig(linkedMapOf("nn_topm" to 3L, "nn_pad_units" to 0.00001)).canonicalLine())
        assertEquals(defaultLine.replace("reject_distance_norm=none", "reject_distance_norm=1e-05"),
            WkhushDecoderContract.parseConfig(mapOf("reject_distance_norm" to 0.00001)).canonicalLine())
        assertEquals(defaultLine.replace("reject_distance_norm=none", "reject_distance_norm=100.0"),
            WkhushDecoderContract.parseConfig(mapOf("reject_distance_norm" to 100L)).canonicalLine())
    }

    @Test fun closedConfigRefusesUnknownKeysAndOutOfDomainValues() {
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("unknown" to 1L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("mode" to "fast", "limit" to 7L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("codec" to "base15", "external_asr" to true)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("codec" to "top3")) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("ortho_lambda_bp" to 10001L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("length_lambda_bp" to 40001L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("top_k" to 0L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("shortlist" to 257L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("shortlist_cap" to 4097L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("max_span_frames" to 129L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("min_orphan_frames" to 65L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("tie_policy" to "last")) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("exact" to "yes")) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("orphan_policy" to "keep")) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("reject_distance_norm" to 101.0)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("reject_distance_norm" to -0.1)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("reject_distance_norm" to Double.NaN)) }
        // Additive top-m domains: nn_topm 1..64 (integer), nn_pad_units 0..4800 (finite number).
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("nn_topm" to 0L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("nn_topm" to 65L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("nn_topm" to 3.0)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("nn_topm" to "3")) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("nn_topm" to true)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("nn_pad_units" to -1L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("nn_pad_units" to -0.1)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("nn_pad_units" to 4801L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("nn_pad_units" to 4800.5)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("nn_pad_units" to Double.NaN)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("nn_pad_units" to Double.POSITIVE_INFINITY)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("nn_pad_units" to "288")) }
        // Values are accepted at both ends of each additive domain.
        assertEquals(1, WkhushDecoderContract.parseConfig(mapOf("nn_topm" to 1L)).nnTopm)
        assertEquals(64, WkhushDecoderContract.parseConfig(mapOf("nn_topm" to 64L)).nnTopm)
        assertEquals(0.0, WkhushDecoderContract.parseConfig(mapOf("nn_pad_units" to 0L)).nnPadUnits, 0.0)
        assertEquals(4800.0, WkhushDecoderContract.parseConfig(mapOf("nn_pad_units" to 4800.0)).nnPadUnits, 0.0)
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
                state = "active", packageVersion = 3, labels = 8, refs = 40))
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

    @Test fun additiveBand0MissPenaltyCslsConfigMatchesTheCppLine() {
        // C++ #440/#441 manifest keys (band0_policy, miss_penalty, csls_beta) are accepted and
        // emitted in the same order as wk_gallery_io.hpp config_line_from_manifest().
        val defaults = WkhushDecoderContract.parseConfig(emptyMap())
        assertEquals("keep", defaults.band0Policy)
        assertEquals(0, defaults.missPenalty)
        assertEquals(0.0, defaults.cslsBeta, 0.0)
        // Explicit defaults leave the legacy 13-key line byte for byte.
        assertEquals(defaultLine, WkhushDecoderContract.parseConfig(linkedMapOf(
            "band0_policy" to "keep", "miss_penalty" to 0L, "csls_beta" to 0.0,
        )).canonicalLine())
        assertEquals("$defaultLine;band0_policy=drop",
            WkhushDecoderContract.parseConfig(mapOf("band0_policy" to "drop")).canonicalLine())
        assertEquals("$defaultLine;miss_penalty=12",
            WkhushDecoderContract.parseConfig(mapOf("miss_penalty" to 12L)).canonicalLine())
        assertEquals("$defaultLine;csls_beta=0.5",
            WkhushDecoderContract.parseConfig(mapOf("csls_beta" to 0.5)).canonicalLine())
        // JSON integer for csls_beta becomes a float value (2.0), -0.0 is normalized away.
        assertEquals("$defaultLine;csls_beta=2.0",
            WkhushDecoderContract.parseConfig(mapOf("csls_beta" to 2L)).canonicalLine())
        assertEquals(defaultLine,
            WkhushDecoderContract.parseConfig(mapOf("csls_beta" to -0.0)).canonicalLine())
        // Full 18-key line: 13 + nn pair + band0_policy + miss_penalty + csls_beta in that order.
        val full = "codec=base15;ortho_lambda_bp=0;length_lambda_bp=12000;top_k=5;shortlist=24;" +
            "shortlist_cap=192;tie_policy=blank;exact=1;exact_only=0;reject_distance_norm=none;" +
            "max_span_frames=128;orphan_policy=drop;min_orphan_frames=2;nn_topm=20;" +
            "nn_pad_units=288.0;band0_policy=drop;miss_penalty=7;csls_beta=0.5"
        val parsed = WkhushDecoderContract.parseConfig(linkedMapOf(
            "codec" to "base15", "ortho_lambda_bp" to 0L, "length_lambda_bp" to 12000L,
            "nn_topm" to 20L, "nn_pad_units" to 288L, "band0_policy" to "drop",
            "miss_penalty" to 7L, "csls_beta" to 0.5,
        ))
        assertEquals("drop", parsed.band0Policy)
        assertEquals(7, parsed.missPenalty)
        assertEquals(0.5, parsed.cslsBeta, 0.0)
        assertEquals(full, parsed.canonicalLine())
        assertEquals(18, full.count { it == ';' } + 1)
        // Explicit default csls_beta adds nothing (the C++ saw_csls && != 0 rule).
        assertEquals("$defaultLine;nn_topm=3;nn_pad_units=288.0",
            WkhushDecoderContract.parseConfig(linkedMapOf("nn_topm" to 3L, "csls_beta" to 0.0)).canonicalLine())
        assertEquals("$defaultLine;nn_topm=3;nn_pad_units=288.0;miss_penalty=4800;csls_beta=2.0",
            WkhushDecoderContract.parseConfig(linkedMapOf(
                "nn_topm" to 3L, "csls_beta" to 2.0, "miss_penalty" to 4800L)).canonicalLine())
    }

    @Test fun additiveBand0MissPenaltyCslsDomainsRefuseOutOfRange() {
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("band0_policy" to "bogus")) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("band0_policy" to 1L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("band0_policy" to true)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("band0_policy" to null)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("miss_penalty" to -1L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("miss_penalty" to 4801L)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("miss_penalty" to 1.5)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("miss_penalty" to "12")) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("miss_penalty" to true)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("csls_beta" to -0.1)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("csls_beta" to 10.0001)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("csls_beta" to Double.NaN)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(
            mapOf("csls_beta" to Double.POSITIVE_INFINITY)) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("csls_beta" to "0.5")) }
        refusal("manifest_invalid") { WkhushDecoderContract.parseConfig(mapOf("csls_beta" to true)) }
        // Both ends of each additive domain are accepted.
        assertEquals("drop", WkhushDecoderContract.parseConfig(mapOf("band0_policy" to "drop")).band0Policy)
        assertEquals("keep", WkhushDecoderContract.parseConfig(mapOf("band0_policy" to "keep")).band0Policy)
        assertEquals(0, WkhushDecoderContract.parseConfig(mapOf("miss_penalty" to 0L)).missPenalty)
        assertEquals(4800, WkhushDecoderContract.parseConfig(mapOf("miss_penalty" to 4800L)).missPenalty)
        assertEquals(0.0, WkhushDecoderContract.parseConfig(mapOf("csls_beta" to 0L)).cslsBeta, 0.0)
        assertEquals(10.0, WkhushDecoderContract.parseConfig(mapOf("csls_beta" to 10.0)).cslsBeta, 0.0)
    }
}
