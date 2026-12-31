package kr.kivilab.appbot
import org.junit.Assert.*
import org.junit.Test
class GitHubWatchRevocationTest {
    @Test fun registryWritesRevocationBeforeCallbackAndRotationKeepsPairing() {
        class Mem:TokenStore {
            var data:String?=null; var fail=false;val revoked=mutableListOf<String>()
            override fun read()=data
            override fun legacyToken():String?=null
            override fun write(json:String):Boolean{if(fail)return false;data=json;return true}
            override fun writeRevocation(json:String,pairingId:String):Boolean{if(fail)return false;data=json;revoked.add(pairingId);return true}
        }
        val mem=Mem();val calls=mutableListOf<String>();val a=ClientRegistry(mem,onRevoke={calls.add(it)})
        val one=a.add("synthetic");val two=a.rotate(one.id)!!
        assertEquals(one.pairingId,two.pairingId);assertTrue(mem.revoked.isEmpty())
        mem.fail=true;assertTrue(runCatching{a.revoke(two.id)}.isFailure);assertTrue(calls.isEmpty());assertTrue(mem.revoked.isEmpty())
        mem.fail=false;a.revoke(two.id);assertEquals(listOf(two.pairingId),mem.revoked);assertEquals(mem.revoked,calls)
    }
}
