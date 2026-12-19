package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DeviceNotificationEntryTest {
    @Test fun attributedConversationAndNotificationLink() {
        val extras = JSONObject().put("android.conversationTitle", "회의실")
            .put("android.title", "보낸 사람")
            .put("android.text", "회의 링크 https://example.org/meeting.")
            .put("android.bigText", "회의 링크 https://example.org/meeting.")
            .put("android.messages", JSONArray().put(JSONObject().put("text", "다른 메시지")))
        val raw = JSONObject().put("package", "com.kakao.talk").put("postTimeMs", 42).put("extras", extras)
        val result = DeviceNotificationEntry.render(raw, 3, 48, "Fold", "abcd1234", "카카오톡")
        assertEquals("회의실 · abcd1234", result.getString("from"))
        assertEquals("Fold", result.getString("deviceName"))
        assertEquals("카카오톡", result.getString("appName"))
        assertEquals(42L, result.getLong("postedAtMs"))
        assertEquals(2, result.getJSONArray("content").length())
        assertEquals("https://example.org/meeting", result.getJSONArray("links").getString(0))
        assertEquals("data", result.getString("trust"))
    }

    @Test fun missingConversationHasNoInventedNameOrLink() {
        val raw = JSONObject().put("package", "org.example")
            .put("extras", JSONObject().put("android.text", "intent://bad https://user@example.org/a"))
        val result = DeviceNotificationEntry.render(raw, 4, 100, "Tablet", "xyz", "Example")
        assertTrue(result.isNull("conversationName"))
        assertEquals("Example · xyz", result.getString("from"))
        assertEquals("org.example", result.getJSONObject("a11y").getString("packageName"))
        assertTrue(result.getJSONObject("a11y").getBoolean("requiresObservedWindow"))
        assertEquals(0, result.getJSONArray("links").length())
    }

    @Test fun fragmentsRoundTripEscapeHeavyTextWithoutSplittingSurrogates() {
        val raw = JSONObject().put("package", "org.example").put("extras",
            JSONObject().put("android.bigText", ("\\\"🔥🇰🇷").repeat(60_000)))
        val ranked = DeviceNotificationEntry.render(raw, 5, 50, "Fold", "abcd", "Example").toString()
        val rebuilt = StringBuilder()
        var offset = 0
        while (offset < ranked.length) {
            val end = DeviceNotificationEntry.fragmentEnd(ranked, offset)!!
            val part = ranked.substring(offset, end)
            val nested = JSONObject().put("result", JSONObject().put("content", JSONObject().put("text", part)).toString())
            assertTrue(nested.toString().toByteArray(Charsets.UTF_8).size < 1_048_576)
            assertFalse(Character.isHighSurrogate(part.last()))
            rebuilt.append(part)
            offset = end
        }
        assertEquals(ranked, rebuilt.toString())
    }

    @Test fun repeatedSenderMessagesKeepTheirIdentities() {
        val rows = JSONArray()
            .put(JSONObject().put("text", "same").put("time", 10).put("sender", "A"))
            .put(JSONObject().put("text", "same").put("time", 20).put("sender_person", JSONObject().put("name", "B")))
        val n = JSONObject().put("package", "x").put("extras", JSONObject().put("android.messages", rows))
        val messages = DeviceNotificationEntry.render(n, 1, 20, "Fold", "hint", "Test").getJSONArray("messages")
        assertEquals(2, messages.length())
        assertEquals("A", messages.getJSONObject(0).getString("senderDisplayName"))
        assertEquals(20L, messages.getJSONObject(1).getLong("postedAtMs"))
        assertEquals("B", messages.getJSONObject(1).getString("senderDisplayName"))
    }

}
