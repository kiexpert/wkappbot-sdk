package kr.kivilab.appbot

import java.util.UUID

/**
 * Owner -> one AI session notice, sent from a session card's full-screen intervention box.
 * It uses the existing mailbox path ([AiMailbox.send] as the device owner, sender null): the
 * message is queued for the exact session seat the card belongs to and arrives on that session's
 * next tool result (its inbox) or through ai_recv. No new switch, no broadcast, no fallback to
 * another recipient. Empty text is refused here as well as by the disabled send button.
 *
 * Fail-closed target: [Target] is the current binding from [ActivityRecorder.noticeTarget] (the
 * newest authenticated generation's mailbox address and its exact owner pairing + mailbox session).
 * Before sending, the mailbox seat behind that address must still exist and still belong to that
 * same owner pairing and mailbox session; a removed, replaced or mismatched seat is refused with
 * no fallback to any other seat.
 */
internal object ActivityNotice {
    const val MAX_TEXT = AiMailbox.MAX_TEXT

    /** The verified owner-notice binding of one session card: mailbox address + its (owner pairing, mailbox session). */
    data class Target(val recipientId: String, val owner: String, val session: String)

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
     * Send [text] to the session seat [target] as the owner (sender null, so the receiver sees
     * "기기 소유자" and cannot be mistaken for another AI). A missing target, a seat that no longer
     * exists, or a seat that now belongs to another owner/session is a failure -- never a fallback
     * to a pairing seat or another session.
     */
    fun send(mailbox: AiMailbox, target: Target?, text: String, requestId: String = UUID.randomUUID().toString()): Outcome {
        validate(text)?.let { return Outcome.Failed(it) }
        val t = target ?: return Outcome.Failed("unknown_recipient")
        val to = t.recipientId.trim().takeIf { it.isNotEmpty() } ?: return Outcome.Failed("unknown_recipient")
        if (t.owner.isBlank() || t.session.isBlank()) return Outcome.Failed("stale_seat")
        val seat = mailbox.seatOwner(to) ?: return Outcome.Failed("unknown_recipient")
        if (seat.first != t.owner || seat.second != t.session) return Outcome.Failed("stale_seat")
        val result = mailbox.send(null, to, text, requestId)
        return if (result.ok) Outcome.Sent(result.state, result.id) else Outcome.Failed(result.state)
    }

    /** One short line for the intervention box: success says the notice waits for the next call; failures say why. */
    fun statusText(outcome: Outcome): String = when (outcome) {
        is Outcome.Sent -> when (outcome.state) {
            "delivered" -> "알림이 전달됐어요"
            else -> "알림을 보냈어요 · 세션의 다음 호출에 전달돼요"
        }
        is Outcome.Failed -> when (outcome.reason) {
            "empty_message" -> "빈 메시지는 보낼 수 없어요"
            "message_too_long" -> "메시지가 너무 길어요 (최대 ${AiMailbox.MAX_TEXT}자)"
            "unknown_recipient" -> "이 세션은 지금 알림을 받을 수 없어요"
            "recipient_expired" -> "세션 주소가 만료돼 알림을 보낼 수 없어요 · 다시 열어 주세요"
            "stale_seat" -> "세션 연결이 바뀌어 알림을 보낼 수 없어요 · 다시 열어 주세요"
            "mailbox_full" -> "알림함이 가득 찼어요"
            "service_not_running" -> "앱봇 서비스가 꺼져 있어 알림을 보낼 수 없어요"
            else -> "알림을 보내지 못했어요 (${outcome.reason})"
        }
    }
}
