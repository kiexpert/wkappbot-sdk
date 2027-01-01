package kr.kivilab.appbot

import java.util.UUID

/**
 * Owner -> one AI session notice, sent from a session card's full-screen intervention box.
 * It uses the existing mailbox path ([AiMailbox.send] as the device owner, sender null): the
 * message is queued for the exact session seat the card belongs to and arrives on that session's
 * next tool result (its inbox) or through ai_recv. No new switch, no broadcast, no fallback to
 * another recipient. Empty text is refused here as well as by the disabled send button.
 */
internal object ActivityNotice {
    const val MAX_TEXT = AiMailbox.MAX_TEXT

    sealed class Outcome {
        data class Sent(val state: String, val messageId: String?) : Outcome()
        data class Failed(val reason: String) : Outcome()
    }

    /** Why [text] cannot be sent, or null when it can: blank, over [AiMailbox.MAX_TEXT] code points or a NUL byte. */
    fun validate(text: String): String? = when {
        text.isBlank() -> "empty_message"
        !AiMailbox.fits(text) -> "message_too_long"
        '\u0000' in text -> "invalid_message"
        else -> null
    }

    /**
     * Send [text] to the session seat [recipientId] as the owner (sender null, so the receiver sees
     * "기기 소유자" and cannot be mistaken for another AI). A missing recipient id is a failure,
     * never a fallback to a pairing seat or another session.
     */
    fun send(mailbox: AiMailbox, recipientId: String?, text: String, requestId: String = UUID.randomUUID().toString()): Outcome {
        validate(text)?.let { return Outcome.Failed(it) }
        val to = recipientId?.trim()?.takeIf { it.isNotEmpty() } ?: return Outcome.Failed("unknown_recipient")
        val result = mailbox.send(null, to, text, requestId)
        return if (result.ok) Outcome.Sent(result.state, result.id) else Outcome.Failed(result.state)
    }

    /** One short line for the intervention box: success says the notice waits for the next call; failures say why. */
    fun statusText(outcome: Outcome): String = when (outcome) {
        is Outcome.Sent -> when (outcome.state) {
            "delivered" -> "알림이 전달됐어요"
            "fetched" -> "알림을 세션이 받았어요"
            else -> "알림을 보냈어요 · 세션의 다음 호출에 전달돼요"
        }
        is Outcome.Failed -> when (outcome.reason) {
            "empty_message" -> "빈 메시지는 보낼 수 없어요"
            "message_too_long" -> "메시지가 너무 길어요 (최대 ${AiMailbox.MAX_TEXT}자)"
            "unknown_recipient" -> "이 세션은 지금 알림을 받을 수 없어요"
            "mailbox_full" -> "알림함이 가득 찼어요"
            "service_not_running" -> "앱봇 서비스가 꺼져 있어 알림을 보낼 수 없어요"
            else -> "알림을 보내지 못했어요 (${outcome.reason})"
        }
    }
}
