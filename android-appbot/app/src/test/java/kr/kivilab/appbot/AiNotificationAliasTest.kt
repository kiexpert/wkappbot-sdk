package kr.kivilab.appbot

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AiNotificationAliasTest {
    @Test fun shortNamesResolveToLegacyHandlersWithoutIntroducingCliNamespace() {
        assertEquals("ai_notification_send", AiNotificationTools.canonicalTool("ai_send"))
        assertEquals("ai_notification_receive", AiNotificationTools.canonicalTool("ai_inbox"))
        assertEquals("ai_notification_receive", AiNotificationTools.canonicalTool("ai_notification_receive"))
        assertEquals("ai_recv", AiNotificationTools.canonicalTool("ai_recv"))
    }

    @Test fun aliasesPreserveSchemasAndHintsAndNeverReplaceTheLegacyNames() {
        val tools = AiNotificationTools.addTools(JSONArray())
        val map = (0 until tools.length()).associate { i -> tools.getJSONObject(i).let { it.getString("name") to it } }
        assertEquals(7, tools.length())
        for ((alias, legacy) in listOf("ai_send" to "ai_notification_send", "ai_inbox" to "ai_notification_receive")) {
            val a = map.getValue(alias)
            val b = map.getValue(legacy)
            assertEquals(b.getJSONObject("inputSchema").toString(), a.getJSONObject("inputSchema").toString())
            assertEquals(b.getJSONObject("annotations").toString(), a.getJSONObject("annotations").toString())
            assertFalse(a.getJSONObject("inputSchema").getBoolean("additionalProperties"))
        }
    }
}
