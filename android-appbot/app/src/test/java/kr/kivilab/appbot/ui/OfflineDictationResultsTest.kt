package kr.kivilab.appbot.ui

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kr.kivilab.appbot.ui.OfflineDictationResults.Evidence.*
import kr.kivilab.appbot.ui.OfflineDictationResults.Outcome.*
import kr.kivilab.appbot.ui.OfflineDictationResults.Write
import org.junit.Assert.*
import org.junit.Test

class OfflineDictationResultsTest {
    private data class Row(val session: String, val sequence: Long, val at: Long, val text: String, val eligible: Boolean)
    private class Fixture {
        val rows = ArrayList<Row>()
        var storage = Write.INSERTED
        var tries = 0
        val boundary = OfflineDictationResults(
            sink = { s, n, at, text, eligible ->
                tries++
                if (storage == Write.INSERTED) rows.add(Row(s, n, at, text, eligible))
                storage
            },
            nowMillis = { 100 },
        )
        val session = boundary.startAuthorizedSession()!!
        val route = boundary.openRoute(session)!!
        val utterance = boundary.beginUtterance(route)!!
    }

    @Test fun onlyAcceptedAudioFinalEntersArchiveAndFinishesPreview() = with(Fixture()) {
        assertTrue(boundary.partial(utterance, 0, "지금 API", audioBacked = true))
        assertEquals(LocalCaptionPreview.View("", "지금 API"), boundary.currentPreview(route))
        assertEquals(REJECTED, boundary.submitFinal(utterance, 1, "예상 오류", UNVERIFIED))
        assertEquals(0, tries)
        assertEquals(ARCHIVED, boundary.submitFinal(utterance, 1, "지금 API 응답", CONFIRMED_CAPTION))
        assertEquals(Row(rows[0].session, 0, 100, "지금 API 응답", true), rows.single())
        assertNull(boundary.currentPreview(route))
        val next = boundary.beginUtterance(route)!!
        assertTrue(boundary.partial(next, 0, "지금 API", true))
        assertEquals(LocalCaptionPreview.View("", "지금 API"), boundary.currentPreview(route))
    }

    @Test fun previewRowChangesOnlyWithCurrentAudioBackedUtterance() = with(Fixture()) {
        fun visible() = DictationLiveRows.Snapshot(
            listOfNotNull(boundary.currentPreview(route)?.let { DictationLiveRows.Row(null, it) }),
            null, captureActive = true).renderRows().single()
        val idle = visible()
        assertFalse(idle.hasText)
        assertTrue(boundary.partial(utterance, 0, "first", true))
        assertEquals(idle.key, visible().key)
        assertEquals("first", visible().view.tentative)
        assertEquals(ARCHIVED, boundary.submitFinal(utterance, 1, "first final", CONFIRMED_REVIEW))
        assertFalse(visible().hasText)
        val next = boundary.beginUtterance(route)!!
        assertTrue(boundary.partial(next, 0, "second", true))
        assertFalse(boundary.partial(utterance, 99, "late first", true))
        assertEquals("second", visible().view.tentative)
        assertEquals("first final", rows.single().text)
    }

    @Test fun busAnnouncementsKeepCurrentAndNextDistinctAfterAnInterruptedRoute() = with(Fixture()) {
        val first = "이번 정류장은 솔바람마당, 다음 정류장은 새벽빛다리입니다."
        val second = "이번 정류장은 새벽빛다리, 다음 정류장은 여울별공원입니다."
        assertFalse(boundary.partial(utterance, 5, "다음 정류장은 여울별공원입니다.", audioBacked = false))
        assertTrue(boundary.partial(utterance, 0, "이번 정류장은 솔바람마당", audioBacked = true))
        assertEquals(ARCHIVED, boundary.submitFinal(utterance, 1, first, CONFIRMED_CAPTION))
        val interrupted = boundary.beginUtterance(route)!!
        assertTrue(boundary.partial(interrupted, 0, "이번 정류장은 새벽빛", audioBacked = true))
        assertTrue(boundary.closeRoute(route))
        val resumedRoute = boundary.openRoute(session)!!
        val resumed = boundary.beginUtterance(resumedRoute)!!
        assertEquals(REJECTED, boundary.submitFinal(
            interrupted, 1, "이번 정류장은 여울별공원입니다.", CONFIRMED_CAPTION
        ))
        assertEquals(ARCHIVED, boundary.submitFinal(resumed, 0, second, CONFIRMED_CAPTION))
        assertEquals(listOf(first, second), rows.map { it.text })
        assertEquals(listOf(0L, 2L), rows.map { it.sequence })
        assertEquals(1, rows.map { it.session }.distinct().size)
        assertTrue(rows.all { it.eligible })
    }

    @Test fun confirmedButUncertainIsArchiveOnly() = with(Fixture()) {
        assertEquals(ARCHIVED, boundary.submitFinal(utterance, 0, "약한 발화", CONFIRMED_REVIEW))
        assertFalse(rows.single().eligible)
    }

    @Test fun predictionAndDuplicatesCannotDriveStablePreview() = with(Fixture()) {
        assertFalse(boundary.partial(utterance, 10, "목소리 없는 예측", false))
        assertNull(boundary.currentPreview(route))
        assertTrue(boundary.partial(utterance, 0, "회의 시작", true))
        assertFalse(boundary.partial(utterance, 0, "회의 계산", true))
        assertFalse(boundary.partial(utterance, -1, "회의 계산", true))
        assertEquals(LocalCaptionPreview.View("", "회의 시작"), boundary.currentPreview(route))
        assertTrue(boundary.partial(utterance, 1, "회의 시작", true))
        assertEquals(LocalCaptionPreview.View("회의 시작", ""), boundary.currentPreview(route))
        assertEquals(emptyList<Row>(), rows)
    }

    @Test fun routeLossRejectsEveryOldCallbackAndPreservesCurrentRoute() = with(Fixture()) {
        assertTrue(boundary.partial(utterance, 0, "옛 경로", true))
        assertTrue(boundary.closeRoute(route))
        assertNull(boundary.currentPreview(route))
        val replacement = boundary.openRoute(session)!!
        val second = boundary.beginUtterance(replacement)!!
        assertTrue(boundary.partial(second, 0, "새 경로", true))
        assertFalse(boundary.closeRoute(route))
        assertFalse(boundary.partial(utterance, 9, "옛 경로", true))
        assertEquals(REJECTED, boundary.submitFinal(utterance, 10, "옛 경로", CONFIRMED_CAPTION))
        assertNull(boundary.currentPreview(route))
        assertEquals(LocalCaptionPreview.View("", "새 경로"), boundary.currentPreview(replacement))
        assertEquals(ARCHIVED, boundary.submitFinal(second, 1, "새 경로", CONFIRMED_CAPTION))
        assertEquals(1L, rows.single().sequence)
    }

    @Test fun stoppedAndSiblingSessionsCannotShareCredentials() = with(Fixture()) {
        assertNull(boundary.startAuthorizedSession())
        assertTrue(boundary.stop(session))
        assertNull(boundary.openRoute(session))
        val next = boundary.startAuthorizedSession()!!
        val nextRoute = boundary.openRoute(next)!!
        assertFalse(boundary.stop(session))
        assertFalse(boundary.partial(utterance, 0, "접근 불가", true))
        assertNull(boundary.beginUtterance(route))
        val nextSpeech = boundary.beginUtterance(nextRoute)!!
        assertEquals(REJECTED, boundary.submitFinal(utterance, 0, "접근 불가", CONFIRMED_CAPTION))
        assertEquals(ARCHIVED, boundary.submitFinal(nextSpeech, 0, "다른 세션", CONFIRMED_CAPTION))
        assertEquals(0L, rows.single().sequence)
    }

    @Test fun sessionKeepsNamespaceWhileNewSessionGetsANewNamespace() = with(Fixture()) {
        assertEquals(ARCHIVED, boundary.submitFinal(utterance, 0, "처음", CONFIRMED_CAPTION))
        val newRoute = boundary.openRoute(session)!!
        assertEquals(ARCHIVED, boundary.submitFinal(boundary.beginUtterance(newRoute)!!, 0, "둘", CONFIRMED_CAPTION))
        assertTrue(boundary.stop(session))
        val newSession = boundary.startAuthorizedSession()!!
        val lastRoute = boundary.openRoute(newSession)!!
        assertEquals(ARCHIVED, boundary.submitFinal(boundary.beginUtterance(lastRoute)!!, 0, "새 세션", CONFIRMED_CAPTION))
        assertEquals(rows[0].session, rows[1].session)
        assertNotEquals(rows[0].session, rows[2].session)
        assertEquals(listOf(0L, 1L, 0L), rows.map { it.sequence })
    }

    @Test fun forgedHandlesAndMalformedFinalsNeverReachStorage() = with(Fixture()) {
        assertNull(boundary.openRoute(OfflineDictationResults.Session()))
        assertNull(boundary.beginUtterance(OfflineDictationResults.Route(OfflineDictationResults.Session())))
        assertFalse(boundary.partial(OfflineDictationResults.Utterance(), 0, "아무 내용", true))
        for (bad in listOf("", " \u00A0", "a\u0000b", "a\u001Bb", "\uD800broken", "broken\uDC00", "한".repeat(4001))) {
            assertEquals(REJECTED, boundary.submitFinal(utterance, 0, bad, CONFIRMED_CAPTION))
        }
        assertEquals(0, tries)
    }

    @Test fun replaysAndDiscardsNeverAppend() = with(Fixture()) {
        assertNull(boundary.beginUtterance(route))
        assertTrue(boundary.partial(utterance, 3, "초고", true))
        assertEquals(REJECTED, boundary.submitFinal(utterance, 3, "마지막", CONFIRMED_CAPTION))
        assertTrue(boundary.discard(utterance))
        assertNull(boundary.currentPreview(route))
        assertEquals(REJECTED, boundary.submitFinal(utterance, 4, "마지막", CONFIRMED_CAPTION))
        val next = boundary.beginUtterance(route)!!
        assertEquals(ARCHIVED, boundary.submitFinal(next, 0, "최종", CONFIRMED_CAPTION))
        assertEquals(REJECTED, boundary.submitFinal(next, 1, "덮어쓰기", CONFIRMED_CAPTION))
        assertEquals(1, tries)
    }

    @Test fun storageFailureNeverPublishesAFinalAndCanRetryWithinActiveRoute() = with(Fixture()) {
        assertTrue(boundary.partial(utterance, 0, "검토 중", true))
        storage = Write.TEMPORARILY_UNAVAILABLE
        assertEquals(RETRY_REQUIRED, boundary.submitFinal(utterance, 1, "검토 완료", CONFIRMED_CAPTION))
        assertEquals(0, rows.size)
        assertEquals(LocalCaptionPreview.View("", "검토 중"), boundary.currentPreview(route))
        storage = Write.INSERTED
        assertEquals(ARCHIVED, boundary.submitFinal(utterance, 1, "검토 완료", CONFIRMED_CAPTION))
        assertEquals(1, rows.size)
    }

    @Test fun existingArchiveRowIsNeverOverwrittenOrReportedAsNew() = with(Fixture()) {
        storage = Write.ALREADY_EXISTS
        assertEquals(REJECTED, boundary.submitFinal(utterance, 0, "충돌", CONFIRMED_CAPTION))
        assertEquals(REJECTED, boundary.submitFinal(utterance, 1, "재전송", CONFIRMED_CAPTION))
        assertEquals(1, tries)
    }

    @Test fun closeSerializesAfterAnAlreadyExecutingWriteAndRejectsPendingNewResults() {
        val pool = Executors.newFixedThreadPool(2)
        val insideSink = CountDownLatch(1)
        val releaseSink = CountDownLatch(1)
        val closing = CountDownLatch(1)
        var tries = 0
        val boundary = OfflineDictationResults(sink = { _, _, _, _, _ ->
            tries++
            insideSink.countDown()
            check(releaseSink.await(3, TimeUnit.SECONDS))
            Write.INSERTED
        })
        try {
            val session = boundary.startAuthorizedSession()!!
            val route = boundary.openRoute(session)!!
            val utterance = boundary.beginUtterance(route)!!
            val finalJob = pool.submit<OfflineDictationResults.Outcome> {
                boundary.submitFinal(utterance, 0, "음성", CONFIRMED_CAPTION)
            }
            assertTrue(insideSink.await(3, TimeUnit.SECONDS))
            val closeJob = pool.submit<Boolean> {
                closing.countDown()
                boundary.closeRoute(route)
            }
            assertTrue(closing.await(3, TimeUnit.SECONDS))
            assertFalse(closeJob.isDone)
            releaseSink.countDown()
            assertEquals(ARCHIVED, finalJob.get(3, TimeUnit.SECONDS))
            assertTrue(closeJob.get(3, TimeUnit.SECONDS))
            assertEquals(REJECTED, boundary.submitFinal(utterance, 1, "늦게 도착", CONFIRMED_CAPTION))
            assertEquals(1, tries)
        } finally {
            releaseSink.countDown()
            pool.shutdownNow()
        }
    }
}
