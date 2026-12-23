package kr.kivilab.appbot

import java.util.UUID

/** The only address used for an AI mailbox; never derived from credentials or client metadata. */
/** [inboxOnly]: an OAuth grant whose owner chose "tools and inbox"; it may receive and acknowledge, nothing else (no send, list, wake, code_wait or dispatch). */
data class AiPairing(val id: String, val name: String, val inboxOnly: Boolean = false) {
    companion object {
        fun newId(): String = UUID.randomUUID().toString()
        fun validId(value: String): Boolean = runCatching { UUID.fromString(value).toString() == value }
            .getOrDefault(false)

        /** Preserve existing valid unique addresses. Allocate IDs for pre-feature records only. */
        fun migrateIds(values: List<String>, create: () -> String = ::newId): List<String> {
            val reserved = values.filter(::validId).toMutableSet()
            val used = mutableSetOf<String>()
            return values.map { id ->
                if (validId(id) && used.add(id)) id
                else {
                    val next = generateSequence(create).first { validId(it) && reserved.add(it) }
                    used.add(next)
                    next
                }
            }
        }
    }
}
