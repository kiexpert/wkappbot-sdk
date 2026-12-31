package kr.kivilab.appbot
import org.junit.Assert.*
import org.junit.Test
class GitHubWatchDraftQueueTest {
    @Test fun perPairCapAndOwnerRevokeNeverStarved() {
        var now=0L;var n=0;val q=GitHubWatchDraftQueue({now}){"id-${++n}"}
        val spec=GitHubWatchRegistry.Spec(1,setOf("pull_request"))
        fun scope(id:String)=GitHubWatchRegistry.Scope(id,42,"owner/repo")
        val a=AiPairing("pair-a","A");val b=AiPairing("pair-b","B")
        val first=q.propose(a,scope(a.id),spec).draft!!
        assertEquals(first,q.propose(a,scope(a.id),spec).draft)
        assertNotNull(q.propose(a,scope(a.id),spec.copy(pull=2)).draft)
        assertEquals("pending_pairing_limit",q.propose(a,scope(a.id),spec.copy(pull=3)).reason)
        assertNotNull(q.propose(b,scope(b.id),spec).draft)
        for(i in 1..13){val pair=AiPairing("other-$i","other");assertNotNull(q.propose(pair,scope(pair.id),spec).draft)}
        assertEquals("pending_limit",q.propose(AiPairing("last","L"),scope("last"),spec).reason)
        val watch=GitHubWatchRegistry.Watch("watch-a",scope(a.id),spec)
        val remove=q.revoke(a,watch,setOf(watch.id))!!;assertEquals(remove,q.revoke(a,watch,setOf(watch.id)))
        assertEquals(watch.id,q.take(remove)!!.revokeId)
        now=GitHubWatchDraftQueue.TTL_MS;assertNull(q.get(first.id));assertNull(q.take(first.id));assertTrue(q.list().isEmpty())
        assertNotNull(q.propose(a,scope(a.id),spec).draft)
    }
}
