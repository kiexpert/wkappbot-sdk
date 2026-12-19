package kr.kivilab.appbot

/** Do not infer a sender from a neighbor, a room name, a title, or the notification's app label. */
internal object KakaoMessageRows {
    data class Field(val resourceId: String?, val text: String?, val description: String?)
    data class Message(val senderDisplayName: String?, val body: String)

    private val senderRole = Regex("(?:^|_)(?:sender(?:_name)?|author(?:_name)?|speaker(?:_name)?)$")
    private val bodyRole = Regex("(?:^|_)(?:message_(?:text|body|content)|text_message|chat_body|chat_content)$")
    private val senderLabel = Regex("^(?:보낸 사람|발신자|Sender)\\s*[:：]\\s*(.+)$", RegexOption.IGNORE_CASE)
    private val bodyLabel = Regex("^(?:메시지 본문|메시지 내용|Message body)\\s*[:：]\\s*(.+)$", RegexOption.IGNORE_CASE)

    fun witnessed(fields: List<Field>): Message? {
        val senders = linkedSetOf<String>()
        val bodies = linkedSetOf<String>()
        for (field in fields) {
            val id = field.resourceId?.substringAfterLast('/').orEmpty().lowercase()
            val value = field.text?.takeIf { it.isNotBlank() }
            val desc = field.description?.takeIf { it.isNotBlank() }
            val senderDesc = desc?.let(senderLabel::matchEntire)?.groupValues?.get(1)
            val bodyDesc = desc?.let(bodyLabel::matchEntire)?.groupValues?.get(1)
            if (senderRole.containsMatchIn(id)) (value ?: senderDesc ?: desc)?.let(senders::add)
            else senderDesc?.let(senders::add)
            if (bodyRole.containsMatchIn(id)) (value ?: bodyDesc ?: desc)?.let(bodies::add)
            else bodyDesc?.let(bodies::add)
        }
        val body = bodies.singleOrNull() ?: return null
        return Message(senders.singleOrNull(), body)
    }
}
