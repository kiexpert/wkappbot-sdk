package kr.kivilab.appbot.ui

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DictationArchiveRefreshTest {
    private val inserted = OfflineDictationResults.Write.INSERTED

    @Test fun successfulInsertWakesSuspendedReaderNotFixedPoll() = runBlocking {
        val signal = DictationArchiveRefresh()
        val seen = signal.currentRevision()
        // Start the actual production wait read before the append returns.
        val pending = async(start = CoroutineStart.UNDISPATCHED) { signal.awaitChange(seen, 1000) }
        assertFalse(pending.isCompleted)
        assertSame(inserted, signal.afterWrite(inserted))
        assertTrue(pending.await())
        assertEquals(seen + 1, signal.currentRevision())
    }

    @Test fun commitsDuringQueryOrBeforeWaitAreNotLostAndCoalesce() = runBlocking {
        val signal = DictationArchiveRefresh()
        val beforeQuery = signal.currentRevision()
        repeat(9) { signal.afterWrite(inserted) }
        assertTrue(signal.awaitChange(beforeQuery))
        val afterQuery = signal.currentRevision()
        assertEquals(beforeQuery + 9, afterQuery)
        assertFalse(signal.awaitChange(afterQuery, 1))
    }

    @Test fun duplicateAndUnavailableDoNotNotifyAndTimeoutIsFallback() = runBlocking {
        val signal = DictationArchiveRefresh()
        val seen = signal.currentRevision()
        for (write in listOf(OfflineDictationResults.Write.ALREADY_EXISTS,
                OfflineDictationResults.Write.TEMPORARILY_UNAVAILABLE)) {
            assertSame(write, signal.afterWrite(write))
            assertEquals(seen, signal.currentRevision())
        }
        assertFalse(signal.awaitChange(seen, 1))
    }

    @Test fun currentResultAdmissionOnlyNotifiesWhenSinkActuallyInserts() = runBlocking {
        val signal = DictationArchiveRefresh()
        var nextWrite = OfflineDictationResults.Write.TEMPORARILY_UNAVAILABLE
        val results = OfflineDictationResults({ _,_,_,_,_ -> signal.afterWrite(nextWrite) })
        val session = checkNotNull(results.startAuthorizedSession())
        val route = checkNotNull(results.openRoute(session))
        val speech = checkNotNull(results.beginUtterance(route))
        val seen = signal.currentRevision()
        assertTrue(results.partial(speech,0,"synthetic partial",true))
        assertEquals(seen,signal.currentRevision())
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { signal.awaitChange(seen) }
        assertEquals(OfflineDictationResults.Outcome.RETRY_REQUIRED,
            results.submitFinal(speech,1,"synthetic final",OfflineDictationResults.Evidence.CONFIRMED_REVIEW))
        assertEquals(seen,signal.currentRevision())
        nextWrite = inserted
        assertEquals(OfflineDictationResults.Outcome.ARCHIVED,
            results.submitFinal(speech,1,"synthetic final",OfflineDictationResults.Evidence.CONFIRMED_REVIEW))
        assertTrue(waiting.await())
        assertEquals(seen+1,signal.currentRevision())
        assertEquals(OfflineDictationResults.Outcome.REJECTED,
            results.submitFinal(speech,2,"duplicate",OfflineDictationResults.Evidence.CONFIRMED_REVIEW))
        val another = checkNotNull(results.beginUtterance(route))
        nextWrite = OfflineDictationResults.Write.ALREADY_EXISTS
        assertEquals(OfflineDictationResults.Outcome.REJECTED,
            results.submitFinal(another,0,"existing",OfflineDictationResults.Evidence.CONFIRMED_REVIEW))
        val after = checkNotNull(results.beginUtterance(route))
        results.stop(session)
        assertEquals(OfflineDictationResults.Outcome.REJECTED,
            results.submitFinal(after,0,"stale",OfflineDictationResults.Evidence.CONFIRMED_REVIEW))
        assertEquals(seen+1,signal.currentRevision())
    }

    @Test fun cancelledScreenWaitNeverRestartsOnLaterInsert() = runBlocking {
        val signal = DictationArchiveRefresh()
        val seen = signal.currentRevision()
        val pending = async(start = CoroutineStart.UNDISPATCHED) { signal.awaitChange(seen, 1000) }
        pending.cancelAndJoin()
        signal.afterWrite(inserted)
        assertTrue(pending.isCancelled)
        assertTrue(signal.awaitChange(seen))
    }
}
