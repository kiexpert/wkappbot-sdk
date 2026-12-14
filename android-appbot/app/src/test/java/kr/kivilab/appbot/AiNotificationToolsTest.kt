package kr.kivilab.appbot

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class AiNotificationToolsTest {
    private val tools = AiNotificationTools.addTools(JSONArray())
    private fun schema(name: String) = (0 until tools.length()).map { tools.getJSONObject(it) }
        .single { it.getString("name") == name }.getJSONObject("inputSchema").getJSONObject("properties")

    @Test fun sendSchemaAdvertisesTheRequestIdRuleTheMailboxEnforces() {
        val send = schema("ai_notification_send")
        assertEquals(AiMailbox.REQUEST_ID_PATTERN, send.getJSONObject("requestId").getString("pattern"))
        assertEquals(AiMailbox.MAX_TEXT, send.getJSONObject("text").getInt("maxLength"))
        assertFalse(send.getJSONObject("recipientId").has("pattern"))
    }

    @Test fun descriptionsTellAnAiHowToReplyAndToFindItself() {
        val text = tools.toString()
        assertTrue(text.contains("fromId"))
        assertTrue(text.contains("isSelf"))
        assertTrue(text.contains("new unique requestId"))
    }
}
