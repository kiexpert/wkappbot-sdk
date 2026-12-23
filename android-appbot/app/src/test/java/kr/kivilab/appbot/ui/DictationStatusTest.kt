package kr.kivilab.appbot.ui

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kr.kivilab.appbot.ui.DictationForegroundGate.Phase
import kr.kivilab.appbot.ui.DictationStatus.Route
import kr.kivilab.appbot.McpActionGate
import kr.kivilab.appbot.RequiredSkills

class DictationStatusTest {
    @Test fun exactReadOnlyArguments() {
        for (route in Route.entries) {
            assertEquals(route, Route.parse("dictation ${route.command}", 1))
            assertEquals(route, Route.parse(JSONArray(listOf("dictation", route.command)), 1))
        }
        for (raw in listOf(null, "dictation", "dictation stop", "dictation start", "dictation status extra",
            "dictation status; sh", "DICTATION status", JSONArray(listOf("dictation", 3)),
            JSONArray(listOf("dictation", "status", "text")))) assertNull(Route.parse(raw, 1))
        assertNull(Route.parse("dictation status", 2))
    }
    @Test fun scopedQueriesDoNotAccessOtherSources() {
        val model = DictationStatus.result(Route.MODEL, true, Phase.STARTING, { "present_unverified" },
            { error("review should not be read") }, { error("archive should not be read") })
        assertEquals(setOf("ok","schema","engine_available","phase","model_status"), model.keys().asSequence().toSet())
        val review = DictationStatus.result(Route.REVIEW, true, Phase.OFF, { error("model") },
            { WhisperReviewStore.Mode.NEXT_CAPTURE }, { error("archive") })
        assertEquals("next_capture", review.getString("whisper_review_mode"))
        assertEquals(setOf("ok","schema","whisper_review_mode"), review.keys().asSequence().toSet())
        val archive = DictationStatus.result(Route.ARCHIVE, true, Phase.OFF, { error("model") }, { error("review") },
            { PrivateDictationArchive.StatusCounts(9,2,8,true) })
        assertEquals(setOf("ok","schema","archive_status","latest_count","review_count","ime_count"), archive.keys().asSequence().toSet())
        assertEquals(9, archive.getInt("latest_count")); assertEquals(2, archive.getInt("review_count")); assertEquals(8, archive.getInt("ime_count"))
    }
    @Test fun unknownArchiveDoesNotLieWithZero() {
        val missing = DictationStatus.result(Route.ALL,false,Phase.OFF,{"unsupported"},{WhisperReviewStore.Mode.OFF},{null})
        assertEquals("unavailable", missing.getString("archive_status"))
        assertTrue(missing.isNull("latest_count")); assertTrue(missing.isNull("review_count")); assertTrue(missing.isNull("ime_count"))
        val empty = DictationStatus.result(Route.ARCHIVE,false,Phase.OFF,{error("model")},{error("review")},
            {PrivateDictationArchive.StatusCounts(0,0,0,false)})
        assertEquals("not_created", empty.getString("archive_status")); assertEquals(0, empty.getInt("latest_count"))
    }
    @Test fun queueDiagnosticsAreNumbersOnlyAndDoNotLoadNativeEngine() {
        val loadedBefore = DictationNativeLibrary.loadedVariant
        val q = DictationQueueSnapshot(1600, 32_000, 2, 640, 320, 80, 4500,
            DictationBacklogMonitor.Level.KEEPING_UP, true)
        val out = DictationStatus.result(Route.ALL, true, Phase.ACTIVE, { "active_verified" },
            { WhisperReviewStore.Mode.ACTIVE }, { null }, q)
        val c = out.getJSONObject("capture_queue")
        assertEquals(setOf("queued_ms", "peak_queued_ms", "capacity_frames", "dropped_frames", "dropped_samples",
            "route_discarded_samples", "platform_estimated_lost_samples", "current_pressure", "historical_loss"), c.keys().asSequence().toSet())
        assertEquals(100L, c.getLong("queued_ms")); assertEquals(2000L, c.getLong("peak_queued_ms"))
        assertEquals(2L, c.getLong("dropped_frames")); assertEquals(80L, c.getLong("platform_estimated_lost_samples"))
        assertEquals("keeping_up", c.getString("current_pressure")); assertTrue(c.getBoolean("historical_loss"))
        assertEquals(loadedBefore, DictationNativeLibrary.loadedVariant)
        assertEquals(loadedBefore.name.lowercase(java.util.Locale.ROOT), out.getString("native_variant"))
    }
    @Test fun everyStatusCommandKeepsTheRealSessionAndIntentGate() {
        val g = McpActionGate { 12345L }
        val hash = "a".repeat(64)
        g.listRequired = true
        g.setRequired(RequiredSkills("fixture-version", mapOf("on-load" to hash)))
        for (route in Route.entries) {
            val a = JSONObject().put("args", JSONArray(listOf("dictation", route.command)))
            assertTrue(g.check(null, "wkappbot_cli", a) is McpActionGate.Decision.Refuse)
            assertTrue(g.check("other", "wkappbot_cli", a) is McpActionGate.Decision.Refuse)
            assertTrue(g.recordRead("owner", "on-load", hash, "fixture-version"))
            if (route == Route.ALL) assertTrue(g.check("owner", "wkappbot_cli", a) is McpActionGate.Decision.Refuse)
            assertTrue(g.recordSearch("owner", 3))
            assertSame(McpActionGate.Decision.Allow, g.check("owner", "wkappbot_cli", a))
            assertTrue(g.check("other", "wkappbot_cli", a) is McpActionGate.Decision.Refuse)
        }
    }
    @Test fun modelStatusNeverDownloadsOrHashes() {
        assertEquals("unsupported", DictationStatus.modelState(false, Phase.OFF) { error("model probe") })
        assertEquals("active_verified", DictationStatus.modelState(true, Phase.ACTIVE) { error("model probe") })
        assertEquals("present_unverified", DictationStatus.modelState(true, Phase.OFF) { true })
        assertEquals("missing_or_inaccessible", DictationStatus.modelState(true, Phase.OFF) { false })
        assertEquals("missing_or_inaccessible", DictationStatus.modelState(true, Phase.OFF) { throw SecurityException() })
    }
}
