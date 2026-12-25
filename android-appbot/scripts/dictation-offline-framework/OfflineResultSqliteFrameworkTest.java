package kr.kivilab.appbot.ui;

import static org.junit.Assert.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public class OfflineResultSqliteFrameworkTest {
    @Test public void verifiedFinalOnlyReachesActualPrivateArchiveAndImeProjection() {
        var context = RuntimeEnvironment.getApplication();
        var results = PrivateOfflineDictationResultsKt.privateOfflineDictationResults(context);
        var refresh = DictationArchiveRefresh.Companion.getCurrent();
        long initialRevision = refresh.currentRevision();
        var session = results.startAuthorizedSession();
        assertNotNull(session);
        var firstRoute = results.openRoute(session);
        var oldSpeech = results.beginUtterance(firstRoute);
        assertTrue(results.partial(oldSpeech, 0L, "아직 확정 전", true));
        assertEquals("아직 확정 전", results.currentPreview(firstRoute).getTentative());
        assertEquals(OfflineDictationResults.Outcome.REJECTED, results.submitFinal(oldSpeech, 1L, "예측 가설",
                OfflineDictationResults.Evidence.UNVERIFIED));
        assertNull("Preview and unverified final cannot even create the database",
                PrivateDictationArchive.openExisting(context));
        assertEquals(initialRevision, refresh.currentRevision());
        assertTrue(results.closeRoute(firstRoute));
        var route = results.openRoute(session);
        assertEquals(OfflineDictationResults.Outcome.REJECTED, results.submitFinal(oldSpeech, 2L, "옛 마이크",
                OfflineDictationResults.Evidence.CONFIRMED_CAPTION));
        assertEquals(initialRevision, refresh.currentRevision());
        for (int i=1; i<=11; ++i) {
            var utterance = results.beginUtterance(route);
            assertTrue(results.partial(utterance, 0L, "실시간", true));
            assertEquals(OfflineDictationResults.Outcome.ARCHIVED, results.submitFinal(utterance, 1L, "온디바이스 API " + i,
                    OfflineDictationResults.Evidence.CONFIRMED_CAPTION));
            assertNull(results.currentPreview(route));
            assertEquals(initialRevision + i, refresh.currentRevision());
            assertEquals(OfflineDictationResults.Outcome.REJECTED, results.submitFinal(utterance, 2L, "중복",
                    OfflineDictationResults.Evidence.CONFIRMED_CAPTION));
            assertEquals(initialRevision + i, refresh.currentRevision());
        }
        var review = results.beginUtterance(route);
        assertEquals(OfflineDictationResults.Outcome.ARCHIVED, results.submitFinal(review, 0L, "검토 대기",
                OfflineDictationResults.Evidence.CONFIRMED_REVIEW));
        assertEquals(initialRevision + 12, refresh.currentRevision());
        assertTrue(results.stop(session));
        try (var archive = PrivateDictationArchive.openExisting(context)) {
            assertNotNull(archive);
            var all = archive.recent(20);
            assertEquals(12, all.size());
            var nine = archive.imeNine();
            assertEquals(9, nine.size());
            for (int i=0; i<9; ++i) {
                assertEquals("온디바이스 API " + (11-i), nine.get(i).displayedText());
                assertEquals(11-i, nine.get(i).sequence());
            }
            assertFalse(all.stream().filter(entry -> entry.original().equals("검토 대기")).findFirst().get().eligible());
            assertTrue(all.stream().map(PrivateDictationArchive.Entry::session).distinct().count() == 1);
            assertFalse(all.stream().anyMatch(entry -> entry.original().equals("중복") ||
                    entry.original().equals("옛 마이크") || entry.original().equals("예측 가설")));
        }
        assertEquals(OfflineDictationResults.Outcome.REJECTED, results.submitFinal(review, 1L, "정지 뒤",
                OfflineDictationResults.Evidence.CONFIRMED_CAPTION));
        assertEquals(initialRevision + 12, refresh.currentRevision());
        System.out.println("OFFLINE_ENGINE_BOUNDARY_ANDROID34: native archive created only after authorized confirmed final; 12 retained, exactly 9 eligible, stale/replay/prediction/Stop excluded");
    }
}
