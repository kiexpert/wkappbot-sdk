package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class KakaoPassiveArchiveRulesTest {
    private val window = MessengerConversationLayout.Box(0, 0, 1080, 1800)
    private val timeline = MessengerConversationLayout.Box(0, 180, 1080, 1650)
    private val composer = MessengerConversationLayout.Box(60, 1650, 900, 1790)

    @Test fun chatTimelineAndComposerAppearTogether() {
        assertEquals(0, MessengerConversationLayout.timeline(listOf(timeline), listOf(composer), window))
    }
    @Test fun roomListAndSearchAreNotTreatedAsConversation() {
        assertNull(MessengerConversationLayout.timeline(listOf(timeline), emptyList(), window))
        assertNull(MessengerConversationLayout.timeline(listOf(timeline),
            listOf(MessengerConversationLayout.Box(40, 80, 900, 150)), window))
    }
    @Test fun ambiguousTimelineCannotClaimChatIdentity() {
        assertNull(MessengerConversationLayout.timeline(listOf(timeline, timeline), listOf(composer), window))
    }
    @Test fun senderAndBodyMustBelongToSameVisibleRow() {
        val sender = KakaoMessageRows.Field("com.kakao.talk:id/archive_sender_name", "Kim", null)
        val msg = KakaoMessageRows.Field("com.kakao.talk:id/archive_message_text", "회의록", null)
        assertEquals(KakaoMessageRows.Message("Kim", "회의록"), KakaoMessageRows.witnessed(listOf(sender, msg)))
        assertEquals(KakaoMessageRows.Message(null, "회의록"), KakaoMessageRows.witnessed(listOf(msg)))
        assertNull(KakaoMessageRows.witnessed(listOf(sender)))
        assertEquals(KakaoMessageRows.Message(null, "회의록"),
            KakaoMessageRows.witnessed(listOf(sender, sender.copy(text = "Lee"), msg)))
    }
    @Test fun labelsAndRawTextAreNotGuessed() {
        val room = KakaoMessageRows.Field("com.kakao.talk:id/room_title", "some room", null)
        val body = KakaoMessageRows.Field(null, null, "메시지 본문: 내용")
        assertEquals(KakaoMessageRows.Message(null, "내용"), KakaoMessageRows.witnessed(listOf(room, body)))
        assertNull(KakaoMessageRows.witnessed(listOf(room, body.copy(description = "내용"))))
    }
}
