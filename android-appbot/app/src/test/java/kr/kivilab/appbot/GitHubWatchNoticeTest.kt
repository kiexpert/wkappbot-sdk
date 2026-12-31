package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GitHubWatchNoticeTest {
    private fun body(id:Long=42,pull:Int=12,delivery:Int=1)=JSONObject().put("kind","github").put("repo","owner/repo")
        .put("number",pull).put("event","pull_request").put("action","opened").put("to",JSONArray())
        .put("registry",true).put("repoId",id).put("pull",true)
        .put("delivery","00000000-0000-0000-0000-"+delivery.toString().padStart(12,'0')).toString()
    @Test fun exactRegisteredPairingNotSharedDisplayNameAndUnwatch() {
        val registry=GitHubWatchRegistry(GitHubWatchRegistryTest.Mem())
        val one=AiPairing("a","same");val two=AiPairing("b","same")
        val mailbox=AiMailbox{100L};mailbox.sync(listOf(one,two))
        val scope=GitHubWatchRegistry.Scope("a",42,"owner/repo")
        val watch=registry.register(scope,GitHubWatchRegistry.Spec(12,setOf("pull_request"))).watch!!
        assertEquals(200,GitHubNotice.deliver(body(),mailbox,registry,setOf("a","b"),{true}){_,_->true})
        assertEquals(1,mailbox.receive("a","a1",waitMs=0).size)
        assertTrue(mailbox.receive("b","b1",waitMs=0).isEmpty())
        assertEquals(200,GitHubNotice.deliver(body(),mailbox,registry,setOf("a","b"),{true}){_,_->true})
        assertEquals(1,mailbox.receive("a","a1",waitMs=0).size)
        assertTrue(registry.remove("a",watch.id).ok)
        assertEquals(200,GitHubNotice.deliver(body(delivery=2),mailbox,registry,setOf("a","b"),{true}){_,_->true})
        assertEquals(1,mailbox.receive("a","a1",waitMs=0).size)
    }
    @Test fun noEnrolledRepoOrRevokedPairingMeansNoNewNotice(){
        val registry=GitHubWatchRegistry(GitHubWatchRegistryTest.Mem())
        val mailbox=AiMailbox{100L};mailbox.sync(listOf(AiPairing("a","same")))
        registry.register(GitHubWatchRegistry.Scope("a",42,"owner/repo"),GitHubWatchRegistry.Spec(12,setOf("pull_request")))
        assertEquals(503,GitHubNotice.deliver(body(),mailbox,registry,setOf("a"),{true}){_,_->false})
        assertTrue(mailbox.receive("a","s",waitMs=0).isEmpty())
        assertEquals(503,GitHubNotice.deliver(body(),mailbox,registry,emptySet(),{true}){_,_->true})
        assertTrue(mailbox.receive("a","s",waitMs=0).isEmpty())
        assertEquals(200,GitHubNotice.deliver(body(43),mailbox,registry,setOf("a"),{true}){_,_->true})
        assertTrue(mailbox.receive("a","s",waitMs=0).isEmpty())
    }

    @Test fun mailboxFullReturnsRetryableAndLegacyCannotEvictRegistryNotes(){
        val registry=GitHubWatchRegistry(GitHubWatchRegistryTest.Mem())
        val mailbox=AiMailbox{100L};mailbox.sync(listOf(AiPairing("a","same")))
        registry.register(GitHubWatchRegistry.Scope("a",42,"owner/repo"),GitHubWatchRegistry.Spec(12,setOf("pull_request")))
        for(i in 1..AiMailbox.MAX_OUTSIDE)
            assertEquals(200,GitHubNotice.deliver(body(delivery=i),mailbox,registry,setOf("a"),{true}){_,_->true})
        assertEquals(503,GitHubNotice.deliver(body(delivery=21),mailbox,registry,setOf("a"),{true}){_,_->true})
        repeat(25){mailbox.outside("same","github","legacy","legacy:$it")}
        val notes=mailbox.receive("a","s",waitMs=0)
        val watches=notes.filter{it.text.startsWith("GitHub github:")}
        assertEquals(AiMailbox.MAX_OUTSIDE,watches.size)
        assertEquals("delivered",mailbox.ack("a",watches.first().id,"s").state)
        assertEquals(200,GitHubNotice.deliver(body(delivery=21),mailbox,registry,setOf("a"),{true}){_,_->true})
    }

    @Test fun acceptedWatchSurvivesRestartAndDiskFailureIsRetryable(){
        val registry=GitHubWatchRegistry(GitHubWatchRegistryTest.Mem())
        val pair=AiPairing("a","same");val mailbox=AiMailbox{100L};mailbox.sync(listOf(pair))
        registry.register(GitHubWatchRegistry.Scope("a",42,"owner/repo"),GitHubWatchRegistry.Spec(12,setOf("pull_request")))
        val dir=java.nio.file.Files.createTempDirectory("watch-mailbox").toFile()
        val file=java.io.File(dir,"mailbox.json")
        val persist=AiMailboxFile.attachWriter(mailbox,file){1000L}
        assertEquals(503,GitHubNotice.deliver(body(),mailbox,registry,setOf("a"),{false}){_,_->true})
        assertEquals(200,GitHubNotice.deliver(body(),mailbox,registry,setOf("a"),persist){_,_->true})
        mailbox.notice("a",null,"task_done","ephemeral")
        assertTrue(persist())
        val reopened=AiMailbox{200L};assertTrue(reopened.restore(file.readText(),1100L));reopened.sync(listOf(pair))
        val pending=reopened.receive("a","session",waitMs=0)
        assertEquals(1,pending.size);assertEquals("github",pending.single().kind)
        assertEquals("delivered",reopened.ack("a",pending.single().id,"session").state)
        val blocked=java.io.File(dir,"missing/never.json")
        val cannotWrite=AiMailboxFile.attachWriter(AiMailbox(),blocked)
        assertFalse(cannotWrite())
        val corrupt=java.io.File(dir,"corrupt.json").apply{writeText("not-json")}
        val recovered=AiMailbox{100L};recovered.sync(listOf(pair))
        val writer=AiMailboxFile.attachWriter(recovered,corrupt){1000L}
        assertTrue(recovered.outsidePairing("a","github","synthetic notice","synthetic-recovery"));assertTrue(writer());assertEquals("not-json",dir.listFiles()!!.single{it.name.startsWith("corrupt.json.corrupt-")}.readText())
        val restored=AiMailbox{200L};assertTrue(restored.restore(corrupt.readText(),1100L));restored.sync(listOf(pair));assertEquals("synthetic notice",restored.receive("a","session",waitMs=0).single().text)
        val retry=java.io.File(dir,"retry.json").apply{writeText("bad-json")};var attempts=0
        val retryWrite=AiMailboxFile.attachWriter(AiMailbox(),retry,moveCorrupt={old,backup-> ++attempts>2 && old.renameTo(backup)}){1000L}
        assertFalse(retryWrite());assertEquals("bad-json",retry.readText());assertTrue(retryWrite())
        assertEquals("bad-json",dir.listFiles()!!.single{it.name.startsWith("retry.json.corrupt-")}.readText())
        dir.deleteRecursively()
    }
}
