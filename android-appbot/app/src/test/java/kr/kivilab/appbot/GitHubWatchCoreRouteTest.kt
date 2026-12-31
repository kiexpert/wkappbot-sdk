package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GitHubWatchCoreRouteTest {
    @Test fun toolsArePairedAndTypedCliUsesSameCaller() {
        val pair=AiPairing("pair-a","display")
        val calls=mutableListOf<Triple<AiPairing,String,JSONObject>>()
        val resolver=object:PairingResolver{
            override fun <T> withCaller(token:String,base:String?,task:(AiPairing)->T):T?=if(token=="fixture")task(pair)else null
        }
        val core=AiNotificationCore(resolver,{ "local" },{null},{_,_->},
            watch={p,name,args -> calls.add(Triple(p,name,args));JSONObject().put("ok",true)})
        assertTrue(core.owns("github_watch"))
        val arg=JSONObject().put("repo","owner/repo").put("events",JSONArray(listOf("pull_request")))
        assertFalse(core.call("unpaired",null,"github_watch",arg)!!.getBoolean("ok"))
        assertTrue(calls.isEmpty())
        assertTrue(core.cli("fixture",null,listOf("ai","watch","owner/repo","pull_request","12")).getBoolean("ok"))
        assertEquals(pair,calls.single().first);assertEquals(12,calls.single().third.getInt("pull"))
        assertTrue(core.call("fixture",null,"github_watch_list",JSONObject())!!.getBoolean("ok"))
        assertEquals("github_watch_list",calls.last().second)
        assertTrue(core.cli("fixture",null,listOf("ai","unwatch","synthetic-id")).getBoolean("ok"))
        assertEquals("github_unwatch",calls.last().second)
        assertFalse(core.cli("fixture",null,listOf("ai","watch","owner/repo","pull_request","NaN")).getBoolean("ok"))
        val tools=core.addTools(JSONArray())
        val map=(0 until tools.length()).associate{val o=tools.getJSONObject(it);o.getString("name") to o.getJSONObject("annotations")}
        assertTrue(map.getValue("github_watch_list").getBoolean("readOnlyHint"))
        assertFalse(map.getValue("github_watch").getBoolean("readOnlyHint"))
        assertFalse(map.getValue("github_unwatch").getBoolean("openWorldHint"))
    }
}
