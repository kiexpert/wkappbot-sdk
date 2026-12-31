package kr.kivilab.appbot
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GitHubWatchRegistryTest {
    class Mem:GitHubWatchRegistry.Store{
        var data:String?=null;var fail=false
        override fun read()=data
        override fun write(value:String):Boolean{if(fail)return false;data=value;return true}
    }
    private val repo=GitHubWatchRegistry.Scope("pair-a",42,"owner/repo")
    private val peer=repo.copy(pairingId="pair-b")
    private val spec=GitHubWatchRegistry.Spec(12,setOf("pull_request"))
    private val f=GitHubWatchRegistry.Fact(42,"owner/repo",true,12,"pull_request","opened")
    @Test fun registrationIsPendingAndRestartIdempotent(){
        val mem=Mem();var n=0
        val a=GitHubWatchRegistry(mem){"id-${++n}"}
        val first=a.register(repo,spec);assertTrue(first.ok);assertEquals("pending_webhook",first.reason)
        assertFalse(first.watch!!.active)
        val b=GitHubWatchRegistry(mem){"id-next"}
        assertEquals(first.watch,b.register(repo,spec).watch)
        assertEquals(1,b.list("pair-a")!!.size);assertEquals(0,b.list("pair-b")!!.size)
    }
    @Test fun requiresVerifiedScopeAndRejectsUnavailableFilters(){
        val a=GitHubWatchRegistry(Mem());assertFalse(a.register(null,spec).ok)
        assertFalse(a.register(repo.copy(repoId=0),spec).ok)
        assertFalse(a.register(repo,spec.copy(events=setOf("push"))).ok)
        for(raw in listOf("""{"events":["pull_request"],"author":"x"}""","""{"events":["pull_request"],"title":"x"}""",
            """{"events":["pull_request"],"label":"x"}""","""{"events":["pull_request"],"callback":"https://x"}""",
            """{"events":["pull_request"],"pull":"12"}""","""{"events":["pull_request","pull_request"]}"""))
            assertNull(raw,GitHubWatchRegistry.parseSpec(JSONObject(raw)))
        assertEquals(spec,GitHubWatchRegistry.parseSpec(JSONObject("""{"events":["pull_request"],"pull":12}""")))
    }
    @Test fun matchesExactRepoPullEventAndRegisteredPairing(){
        val a=GitHubWatchRegistry(Mem());a.register(repo,spec);a.register(peer,spec)
        for(bad in listOf(f.copy(repoId=99),f.copy(repo="owner/other"),f.copy(number=13),f.copy(event="issue_comment"),
            f.copy(pull=false),f.copy(action="deleted")))assertTrue(a.acceptVerifiedFact(bad,setOf("pair-a","pair-b")).recipients.isEmpty())
        assertFalse(a.acceptVerifiedFact(f,emptySet()).ok)
        assertEquals(setOf("pair-a"),a.acceptVerifiedFact(f,setOf("pair-a")).recipients)
        assertTrue(a.list("pair-a")!!.single().active);assertFalse(a.list("pair-b")!!.single().active)
    }
    @Test fun foreignUnmountCannotRemoveAndOwnRemovalStopsDelivery(){
        val a=GitHubWatchRegistry(Mem());val id=a.register(repo,spec).watch!!.id
        assertFalse(a.remove("pair-b",id).ok);assertTrue(a.remove("pair-a",id).ok)
        assertTrue(a.acceptVerifiedFact(f,setOf("pair-a")).recipients.isEmpty())
    }
    @Test fun storageFailureAndCorruptionFailClosed(){
        val mem=Mem();val a=GitHubWatchRegistry(mem);mem.fail=true
        assertFalse(a.register(repo,spec).ok);assertTrue(a.list("pair-a")!!.isEmpty())
        mem.fail=false;a.register(repo,spec);mem.fail=true
        assertFalse(a.acceptVerifiedFact(f,setOf("pair-a")).ok)
        assertFalse(a.list("pair-a")!!.single().active)
        mem.data="bad";assertNull(a.list("pair-a"));assertFalse(a.acceptVerifiedFact(f,setOf("pair-a")).ok)
    }
    @Test fun boundedRegistryNoSilentEvictions(){
        val a=GitHubWatchRegistry(Mem());repeat(GitHubWatchRegistry.MAX_WATCHES){assertTrue(a.register(repo,spec.copy(pull=it+1)).ok)}
        assertFalse(a.register(repo,spec.copy(pull=100)).ok)
        assertEquals(GitHubWatchRegistry.MAX_WATCHES,a.list("pair-a")!!.size)
    }

    @Test fun snapshotNeverCarriesPairingIdentityAndRevisionSurvivesRestart(){
        val mem=Mem();val a=GitHubWatchRegistry(mem)
        assertEquals(0L,a.snapshot("synthetic_nonce_0001","synthetic_epoch_0001")!!.getLong("revision"))
        val one=a.register(repo,spec).watch!!;a.register(peer,spec)
        val snap=a.snapshot("synthetic_nonce_0001","synthetic_epoch_0001")!!
        assertEquals(2L,snap.getLong("revision"))
        assertEquals(1,snap.getJSONArray("rows").length())
        assertFalse(snap.toString().contains("pair-a"));assertFalse(snap.toString().contains("pair-b"))
        val b=GitHubWatchRegistry(mem)
        assertTrue(b.remove("pair-a",one.id).ok)
        val next=b.snapshot("synthetic_nonce_0002","synthetic_epoch_0001")!!
        assertEquals(3L,next.getLong("revision"))
        assertEquals(1,next.getJSONArray("rows").length())
        assertTrue(b.acceptVerifiedFact(f,setOf("pair-b")).recipients.contains("pair-b"))
        assertEquals(3L,b.snapshot("synthetic_nonce_0003","synthetic_epoch_0001")!!.getLong("revision"))
    }

    @Test fun unwatchCompletionOrdersBeforeSubsequentEnqueue(){
        val r=GitHubWatchRegistry(Mem());val id=r.register(repo,spec).watch!!.id
        val entered=java.util.concurrent.CountDownLatch(1)
        val release=java.util.concurrent.CountDownLatch(1)
        val removed=java.util.concurrent.CountDownLatch(1)
        val failure=java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val pool=java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            pool.submit {
                try {
                    val out=r.acceptVerifiedFact(f,setOf("pair-a")){entered.countDown();release.await(2,java.util.concurrent.TimeUnit.SECONDS)}
                    assertTrue(out.ok)
                }catch(t:Throwable){failure.set(t)}
            }
            assertTrue(entered.await(2,java.util.concurrent.TimeUnit.SECONDS))
            pool.submit{try{assertTrue(r.remove("pair-a",id).ok)}catch(t:Throwable){failure.set(t)}finally{removed.countDown()}}
            assertFalse(removed.await(50,java.util.concurrent.TimeUnit.MILLISECONDS))
            release.countDown()
            assertTrue(removed.await(2,java.util.concurrent.TimeUnit.SECONDS))
            failure.get()?.let{throw it}
            var enqueued=0
            assertTrue(r.acceptVerifiedFact(f,setOf("pair-a")){enqueued++;true}.ok)
            assertEquals(0,enqueued)
        }finally{release.countDown();pool.shutdownNow()}
    }
    @Test fun explicitlyRevokedPairingStopsBlockingOthers() {
        val mem=Mem();val a=GitHubWatchRegistry(mem);a.register(repo,spec);a.register(peer,spec)
        assertFalse(a.acceptVerifiedFact(f,setOf("pair-b")).ok)
        mem.fail=true;assertFalse(a.removePairings(setOf("pair-a")).ok);assertEquals(1,a.list("pair-a")!!.size)
        mem.fail=false;assertTrue(a.removePairings(setOf("pair-a")).ok)
        val b=GitHubWatchRegistry(mem);val admission=b.acceptVerifiedFact(f,setOf("pair-b"))
        assertTrue(admission.ok);assertEquals(setOf("pair-b"),admission.recipients)
        assertEquals("already_absent",b.removePairings(setOf("pair-a")).reason)
    }
}
