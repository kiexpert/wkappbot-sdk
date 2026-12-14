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
        assertTrue(text.contains("subscriber_in_use"))
        assertTrue(text.contains("subscribers lists"))
    }

    @Test fun receiveAndAckTakeAnOptionalSubscriberName() {
        for (name in listOf("ai_notification_receive", "ai_notification_ack", "ai_notification_send")) {
            val tool = (0 until tools.length()).map { tools.getJSONObject(it) }.single { it.getString("name") == name }
            val input = tool.getJSONObject("inputSchema")
            val required = input.getJSONArray("required").let { r -> (0 until r.length()).map(r::getString) }
            assertFalse(name, "subscriber" in required)
            assertEquals(AiMailbox.REQUEST_ID_PATTERN,
                input.getJSONObject("properties").getJSONObject("subscriber").getString("pattern"))
        }
        assertTrue(AiMailbox.validSubscriber("duet-1"))
        assertFalse(AiMailbox.validSubscriber("duet 1"))
    }

    @Test fun theHarnessChecksTheSameSendItWillRun() {
        val base = org.json.JSONObject().put("recipientId", "r").put("text", "hi").put("requestId", "q1")
        assertEquals(listOf("ai-notification", "send", "r", "hi", "q1"), AiNotificationTools.sendArgv(base))
        assertEquals(listOf("ai-notification", "send", "r", "hi", "q1", "duet"),
            AiNotificationTools.sendArgv(org.json.JSONObject(base.toString()).put("subscriber", "duet")))
    }
}
