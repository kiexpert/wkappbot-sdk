package kr.kivilab.appbot.bell

import org.json.JSONException
import org.json.JSONObject

internal class BellInboxEntry(val seq: Long, val frame: BellInboxFrame, val alreadyAcked: Boolean)
internal class BellInboxPage(val items: List<BellInboxEntry>, val nextCursor: Long, val leaseMs: Long)

/**
 * Pulling an authenticated /v1 page does not acknowledge any message. Server cursor
 * is only a suggestion; a consumer must keep its old cursor until all items are
 * accepted or a durable failure/retry entry is recorded.
 */
internal object WkSigBellPages {
    private val identifier = Regex("[A-Za-z0-9_-]{1,128}")
    private val eventKind = Regex("[a-z0-9][a-z0-9_.:-]{0,47}")

    fun inbox(reply: BellReply, after: Long): BellInboxPage? {
        if (reply.httpStatus != 200 || after < 0) return null
        return try {
            val json = JSONObject(reply.body)
            if (json.opt("registered") != true) return null
            val lease = positiveInteger(json.opt("leaseMs"))?.takeIf { it in 1..300_000 } ?: return null
            val items = json.optJSONArray("items") ?: return null
            if (items.length() > 64) return null
            val unique = mutableSetOf<String>()
            var seq = after
            val result = ArrayList<BellInboxEntry>(items.length())
            for (n in 0 until items.length()) {
                val item = items.optJSONObject(n) ?: return null
                val next = positiveInteger(item.opt("seq"))?.takeIf { it > seq } ?: return null
                val id = (item.opt("eventId") as? String)?.takeIf { identifier.matches(it) && unique.add(it) } ?: return null
                val source = (item.opt("fromId") as? String)?.takeIf(identifier::matches) ?: return null
                val kind = (item.opt("kind") as? String)?.takeIf(eventKind::matches) ?: return null
                val d = item.opt("d") as? String ?: return null
                if (WkSigBellEnvelope.peekKeyId(d) != item.opt("kid")) return null
                val acked = item.opt("acked") as? Boolean ?: return null
                result += BellInboxEntry(next, BellInboxFrame(id, source, kind, d), acked)
                seq = next
            }
            val cursor = positiveInteger(json.opt("nextCursor")) ?: return null
            if (cursor != seq) return null
            BellInboxPage(result, cursor, lease)
        } catch (_: JSONException) {
            null
        } catch (_: WkSigBellEnvelope.InvalidEnvelope) {
            null
        }
    }
    private fun positiveInteger(value: Any?): Long? =
        when (value) {
            is Int -> value.toLong()
            is Long -> value
            else -> null
        }?.takeIf { it >= 0 }
}
