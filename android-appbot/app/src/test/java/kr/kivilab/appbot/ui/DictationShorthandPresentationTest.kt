package kr.kivilab.appbot.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * Owner direction 2027-01-02:
 *  - "스위치는 제거하고 속기외엔 화면에 나오지않게하고 고정폰트 써주삼. 줄전체가 쓸데없이 흔들림"
 *  - "그리고 인식된글자는 속삭토큰 표시 안해도됨"
 *
 * The dictation screen draws the pure shorthand stream only: recognized Hangul text
 * (its token is never repeated beside it) or the whisper-token glyph bar of unread audio
 * (the actual shorthand glyph characters, never a Base64url encoding), in a fixed-width
 * font (FontFamily.Monospace + fontFeatureSettings = "tnum"). No switch or display
 * toggle, external-ASR sentence, review overlay, guess text, metric badge, counter,
 * graph, route/queue label or other status phrase is drawn there.
 */
class DictationShorthandPresentationTest {
    private val main = File("src/main/java/kr/kivilab/appbot/ui")
    private val GLYPH_ALPHABET = "·▁▂▃▄⠁⠃⠇⡇"
    private fun view(stable: String = "", tentative: String = "") = LocalCaptionPreview.View(stable, tentative)
    private fun progress(glyphs: String, breaks: List<Int> = emptyList()) =
        DictationLiveProgress.collecting(5, glyphs, breaks)
    private fun row(view: LocalCaptionPreview.View = view(), progress: DictationLiveProgress? = null,
        state: DictationLiveRows.SourceState = DictationLiveRows.SourceState.ACTIVE, finished: Boolean = false) =
        DictationLiveRows.Row(null, view, progress, state, finished = finished)

    @Test fun unreadAudioShowsOnlyTheWhisperTokenGlyphBar() {
        assertEquals(DictationShorthandPresentation.Line("▁", token = true),
            DictationShorthandPresentation.liveLine(row(progress = progress("▁"))))
        assertEquals("▃", DictationShorthandPresentation.liveLine(row(progress = progress("▃")))!!.text)
        assertTrue(DictationShorthandPresentation.liveLine(row(progress = progress("▁▂")))!!.token)
        assertEquals("▁▂", DictationShorthandPresentation.liveLine(row(progress = progress("▁▂")))!!.text)
        // No glyph yet: nothing is drawn, so no waiting/collecting placeholder exists.
        assertNull(DictationShorthandPresentation.liveLine(row(progress = progress(""))))
        assertNull(DictationShorthandPresentation.liveLine(row()))
    }

    @Test fun unreadGlyphBarIsNeverBase64urlEncoded() {
        // Regression for r2303: the live screen showed Base64url "8SIiIiIiIg" instead of the
        // shorthand glyph bar. Twelve '▂' glyphs must stay as those twelve glyph characters.
        val glyphs = "▂".repeat(12)
        val bar = DictationShorthandPresentation.unreadToken(row(progress = progress(glyphs)))!!
        assertEquals(glyphs, bar)
        assertNotEquals("8SIiIiIiIg", bar)
        assertNotEquals(DictationChatPresentation.encodeAcoustic(glyphs), bar)
        assertTrue(bar.all { it in GLYPH_ALPHABET })
        assertFalse(bar.any { it in "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_=" })
        // The presentation source itself never calls the Base64url acoustic codec.
        val src = File(main, "DictationShorthandPresentation.kt").readText()
        assertFalse(src.contains("encodeAcoustic"))
        assertFalse(src.contains("CompactAcousticDisplayCodec"))
    }

    @Test fun glyphAlphabetIsExactlyTheNineShorthandGlyphsAndMatchesTheLegacyCodec() {
        val nine = "·▁▂▃▄⠁⠃⠇⡇"
        assertEquals(nine, GLYPH_ALPHABET)
        assertEquals(nine, DictationShorthandPresentation.GLYPH_ALPHABET)
        assertEquals(9, DictationShorthandPresentation.GLYPH_ALPHABET.length)
        // The earlier Base64url acoustic codec rejected any character outside these nine (null).
        // The glyph-bar path keeps exactly the same accepted alphabet.
        for (glyph in nine) {
            assertNotNull("legacy codec must accept $glyph",
                DictationChatPresentation.encodeAcoustic(glyph.toString()))
            assertEquals(glyph.toString(), DictationShorthandPresentation.unreadToken(
                row(progress = progress(glyph.toString()))))
        }
        for (unknown in listOf("A", "a", "0", "9", "-", "_", "=", " ", "\n", "…",
            "▅", "█", "⠿", "⠉", "가", "8SIiIiIiIg")) {
            assertNull("legacy codec must reject $unknown",
                DictationChatPresentation.encodeAcoustic(unknown))
            assertNull("unreadToken must reject $unknown",
                DictationShorthandPresentation.unreadToken(row(progress = progress(unknown))))
            assertNull("liveLine must draw nothing for $unknown",
                DictationShorthandPresentation.liveLine(row(progress = progress(unknown))))
        }
    }

    @Test fun unknownGlyphCharacterMixedInIsRejectedAsNull() {
        // Review item: encodeAcoustic returned null for any character outside the nine glyphs so
        // nothing was drawn. The raw glyph bar must keep that check and return null as well.
        for (mixed in listOf("▁X", "▁▂가", "▁ ▂", "▁▂▅", "▁⠿▂", "8SIiIiIiIg", "AQ",
            "▁\n", "▁-▂", "▁=_▂", "▁▂▃▄⠁⠃⠇⡇·\u0000")) {
            assertNull("unreadToken: $mixed",
                DictationShorthandPresentation.unreadToken(row(progress = progress(mixed))))
            assertNull("liveLine: $mixed",
                DictationShorthandPresentation.liveLine(row(progress = progress(mixed))))
        }
        // The check covers the newest chunk that would be drawn (the same slice the Base64url
        // path encoded): junk in an older chunk does not block the current chunk ...
        assertEquals("▁▂", DictationShorthandPresentation.unreadToken(
            row(progress = progress("▁X▁▂", listOf(2)))))
        // ... while junk inside the drawn chunk rejects the whole bar.
        assertNull(DictationShorthandPresentation.unreadToken(
            row(progress = progress("▁▂X▁▂", listOf(2)))))
        // The 12-glyph tail is the drawn slice: an unknown character inside it rejects the bar,
        // and one older than the newest 12 is dropped before validation, as before.
        assertNull(DictationShorthandPresentation.unreadToken(
            row(progress = progress("▁".repeat(12) + "X"))))
        assertEquals("▁".repeat(12), DictationShorthandPresentation.unreadToken(
            row(progress = progress("X" + "▁".repeat(12)))))
    }

    @Test fun recognizedTextIsShownAloneWithoutRepeatingItsToken() {
        // "그리고 인식된글자는 속삭토큰 표시 안해도됨": once text is recognized (stable),
        // the row shows that Hangul text alone — even if glyph progress is still attached.
        val recognized = DictationShorthandPresentation.liveLine(row(view("가나다"), progress("▁▂▃")))
        assertEquals(DictationShorthandPresentation.Line("가나다", token = false), recognized)
        assertFalse(recognized!!.token)
        assertFalse(recognized.text.any { it in "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_=()" })
        assertEquals("가나다", DictationShorthandPresentation.recognized(row(view(" 가나다 "))))
        assertNull(DictationShorthandPresentation.unreadToken(row(view("가나다"), progress("▁"))))
    }

    @Test fun mixedRecognizedAndUnreadRowShowsRecognizedTextOnlyUntilBoundaryEvidence() {
        // Known limit (review note): recognized text and the unread glyphs carry no common
        // boundary evidence, so while a row has recognized text its trailing unread glyphs
        // are not guessed as a separate token. The row shows the recognized text alone.
        val mixed = row(view("앞 단어"), progress("▁▂"))
        assertEquals(DictationShorthandPresentation.Line("앞 단어", token = false),
            DictationShorthandPresentation.liveLine(mixed))
        assertNull(DictationShorthandPresentation.unreadToken(mixed))
        // Without recognized text the same unread glyphs are the row's bar.
        assertEquals("▁▂", DictationShorthandPresentation.unreadToken(mixed.copy(view = view())))
        // A next utterance is a new row, so its unread glyphs show as its own bar again.
        assertEquals(DictationShorthandPresentation.Line("▁▂", token = true),
            DictationShorthandPresentation.liveLine(mixed.copy(view = view())))
    }

    @Test fun tentativeGuessTextIsNeverDrawn() {
        // A preview hypothesis (tentative part) is a guess: it is not screen output.
        assertNull(DictationShorthandPresentation.liveLine(row(view(tentative = "추측 문장"))))
        assertEquals(DictationShorthandPresentation.Line("▁", token = true),
            DictationShorthandPresentation.liveLine(row(view(tentative = "추측"), progress("▁"))))
    }

    @Test fun finishedAndEndedRowsNeverShowAToken() {
        val finished = row(progress = progress("▁"), finished = true)
        assertNull(DictationShorthandPresentation.unreadToken(finished))
        assertEquals(DictationShorthandPresentation.Line("끝", token = false),
            DictationShorthandPresentation.liveLine(row(view("끝"), progress("▁"), finished = true)))
        assertNull(DictationShorthandPresentation.liveLine(
            row(progress = progress("▁"), state = DictationLiveRows.SourceState.ENDED)))
    }

    @Test fun unassignedProgressIsUsedOnlyWithoutOwnProgress() {
        val tail = progress("▂")
        assertEquals("▂", DictationShorthandPresentation.unreadToken(row(), tail))
        // The row's own unread glyphs win over the unassigned tail.
        assertEquals("▃", DictationShorthandPresentation.unreadToken(row(progress = progress("▃")), tail))
        // An ended source row shows no token even when unassigned audio exists.
        assertNull(DictationShorthandPresentation.unreadToken(
            row(state = DictationLiveRows.SourceState.ENDED), tail))
    }

    @Test fun tokenIsBoundedToTheNewestTwelveUnreadGlyphsAndNewestChunk() {
        val glyphs = "▁▂▃▄".repeat(6) // 24 glyphs -> newest 12 only
        val bar = DictationShorthandPresentation.unreadToken(row(progress = progress(glyphs)))!!
        assertEquals(glyphs.takeLast(DictationShorthandPresentation.MAX_TOKEN_GLYPHS), bar)
        assertEquals(12, bar.length)
        assertTrue(bar.all { it in GLYPH_ALPHABET })
        // Only the newest candidate chunk is shown: ▃⠁ after break 3.
        val chunked = DictationShorthandPresentation.unreadToken(
            row(progress = progress("▁▁▁▃⠁", listOf(3))))!!
        assertEquals("▃⠁", chunked)
    }

    @Test fun fixedWidthFontContractIsMonospaceWithTabularFigures() {
        assertEquals("Monospace", DictationShorthandPresentation.MONOSPACE_FONT_FAMILY)
        assertEquals("tnum", DictationShorthandPresentation.TABULAR_FIGURES_FEATURE)
        val header = File(main, "DictationCompactGuideHeader.kt").readText()
        val mono = header.substringAfter("fun dictationMonoStyle(").substringBefore("fun DictationCompactGuideHeader")
        assertTrue(mono.contains("fontFamily = FontFamily.Monospace"))
        assertTrue(mono.contains("fontFeatureSettings = DictationShorthandPresentation.TABULAR_FIGURES_FEATURE"))
        assertTrue(mono.contains("letterSpacing = 0.sp"))
        // The live shorthand line (dictationMemoStyle) and the updating Guide line both use it.
        assertTrue(header.substringAfter("fun dictationMemoStyle(").contains("dictationMonoStyle("))
        assertTrue(header.contains("style = dictationMonoStyle(MaterialTheme.typography.labelMedium)"))
        // Host-side width check is UNVERIFIED_ON_EMULATOR: this host JVM has no Android
        // FontFamily.Monospace ("monospace" family = DroidSansMono.ttf plus framework fallback)
        // and no emulator, so equal advance of the nine glyphs cannot be measured here.
        // DictationLocalGitInstrumentation measures the nine advances with Typeface.MONOSPACE on
        // the API 34 emulator in the CI job "Private dictation Git Android UI + native archive
        // (synthetic)"; its measured line is recorded in android-appbot/docs/dictation-shorthand-only-screen.md
        // (· 22.00px vs the other eight glyphs 25.00px at 14sp -> equal=false).
    }

    @Test fun dictationScreenHasNoSwitchOrDisplayToggle() {
        val screen = listOf("DictationCanaryControls.kt", "DictationLiveStrip.kt", "DictationTimelineRows.kt",
            "DictationLiveRows.kt", "DictationCompactGuideHeader.kt", "PrivateDictationTimeline.kt",
            "HomeDictationCard.kt", "DictationLocalGitControls.kt")
        for (name in screen) {
            val source = File(main, name).readText()
            assertFalse(name, source.contains("Switch("))
            assertFalse(name, source.contains("Checkbox("))
            assertFalse(name, source.contains("toggleable"))
        }
        val controls = File(main, "DictationCanaryControls.kt").readText()
        assertFalse(controls.contains("dictation_external_asr_switch"))
        assertFalse(controls.contains("DictationSpeakerDownloadRow"))
        assertFalse(controls.contains("prepareSpeaker"))
        assertFalse(controls.contains("DictationQueueStateLabel"))
        assertFalse(controls.contains("DictationCaptureRouteLabel"))
        assertFalse(controls.contains("약한 음향 단서"))
        assertTrue(controls.contains("DictationCaptureStopControl("))
        assertTrue(controls.contains("Manifest.permission.RECORD_AUDIO"))
    }

    @Test fun statusBadgeDetailsToggleMetricGraphAndNoiseFoldAreNotDrawn() {
        assertFalse("metric graph removed", File(main, "DictationMetricGraph.kt").exists())
        val strip = File(main, "DictationLiveStrip.kt").readText()
        assertFalse(strip.contains("clickable"))
        assertFalse(strip.contains("측정값 펼치기"))
        assertFalse(strip.contains("DictationStatusBadgeLine"))
        assertFalse(strip.contains("DictationStatusBadge"))
        assertFalse(strip.contains("DictationMetricGraph"))
        assertFalse(strip.contains("badgeDetails"))
        val timeline = File(main, "PrivateDictationTimeline.kt").readText()
        for (gone in listOf("DictationStatusBadgeLine", "DictationStatusBadge", "DictationMetricGraph",
            "DictationNoiseSummaryRow", "DictationStatusEventRow", "DictationStatusTimeline",
            "WhisperReviewStore", "WhisperReviewPresentation", "reviewRows", "noiseSummary",
            "dictationOrientationBackdrop", "rememberDictationOrientation", "dictation_orientation")) {
            assertFalse("PrivateDictationTimeline: $gone", timeline.contains(gone))
        }
        val src = File(main, "DictationShorthandPresentation.kt").readText()
        assertTrue(src.contains("pure wkhush only"))
    }

    @Test fun liveRowDrawsShorthandOnlyWithoutSpeakerLabelOrPlaceholder() {
        val rows = File(main, "DictationTimelineRows.kt").readText()
        val live = rows.substringAfter("internal fun DictationLiveSourceRow(").substringBefore("internal fun dictationNeutralShadow")
        assertTrue(live.contains("DictationShorthandPresentation.liveLine("))
        assertFalse(live.contains("local_dictation_live_speaker_label"))
        assertFalse(live.contains("(대기 중)"))
        assertFalse(live.contains("속기 중)"))
        assertFalse(live.contains("약한 입력 신호"))
        assertFalse(live.contains("words"))
        assertFalse(live.contains("tentative"))
        assertFalse(live.contains("displayAcoustic"))
        assertFalse(live.contains("shownCode"))
        assertFalse(live.contains("wordsState"))
    }

    @Test fun homeCompactCardShowsLiveShorthandRowsOnly() {
        val timeline = File(main, "PrivateDictationTimeline.kt").readText()
        val compact = timeline.substringAfter("if (compact) {").substringBefore("return")
        assertTrue(compact.contains("DictationCompactFeed("))
        assertTrue(compact.contains("renderLive"))
        assertFalse(compact.contains("PrivateDictationArchive"))
        assertFalse(compact.contains("DictationStatus"))
        assertFalse(compact.contains("Whisper"))
        assertFalse(compact.contains("dictation_home_empty"))
    }
}
