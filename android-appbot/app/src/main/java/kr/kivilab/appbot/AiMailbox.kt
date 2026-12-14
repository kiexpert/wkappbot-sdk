package kr.kivilab.appbot

import java.util.UUID

/** In-process, bounded mailbox. A receipt means the receiving client explicitly acknowledged. */
internal class AiMailbox(private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    /** [self] marks the caller's own entry, so an AI can tell itself apart from same-named pairings. */
    data class Peer(val id: String, val name: String, val listening: Boolean, val self: Boolean = false)
    /** [fromId] is the sender's recipientId, so a receiver can reply; null for the owner and device events. */
    data class Note(val id: String, val from: String, val text: String, val createdAt: Long, val tabSlot: Int? = null,
                    val fromId: String? = null)
    data class Result(val state: String, val id: String? = null) {
        val ok get() = state == "queued" || state == "delivered"
    }

    /** A named reader of one pairing: AIs that share a credential each keep their own read position. */
    private class Subscriber(val joined: Long, var seen: Long)
    private class Seat(val id: String, var name: String, var seen: Long, var receiveUntil: Long = Long.MIN_VALUE,
                       var registered: Boolean = false) {
        val subscribers = linkedMapOf<String, Subscriber>()
    }
    private class Entry(
        val sender: String?, val target: String, val note: Note, val key: String,
        var delivered: Boolean = false, var fetched: Boolean = false,
        val receiverSession: String? = null,
    ) {
        val fetchedBy = mutableSetOf<String>()
        val ackedBy = mutableSetOf<String>()
    }

    /** What a sender or receiver still needs to know about a message after it left the mailbox. */
    private class Gone(val sender: String?, val target: String, val state: String)

    private val seats = mutableMapOf<String, Seat>()
    private val entries = linkedMapOf<String, Entry>()
    private val gone = linkedMapOf<String, Gone>()

    @Synchronized fun seen(token: String, name: String, address: String = UUID.randomUUID().toString()) {
        val now = clock()
        val seat = seats.getOrPut(token) { Seat(address, name, now) }
        seat.seen = now
        seat.name = name
    }

    /**
     * Every pairing the owner has registered on this phone (named connections and OAuth pairings) is a
     * recipient, whether or not it has called since the app process started. Without this, an AI that was
     * quiet for five minutes, or any AI after an app restart or update, silently left the directory.
     * Being listed never means ready: canReceive still needs the recipient's own live receive lease.
     */
    @Synchronized fun sync(registered: List<AiPairing>) {
        val ids = registered.associateBy { it.id }
        seats.forEach { (key, seat) -> seat.registered = key in ids }
        for ((id, pairing) in ids) {
            val seat = seats.getOrPut(id) { Seat(id, pairing.name, clock() - PEER_MS, registered = true) }
            seat.name = pairing.name
            seat.registered = true
        }
    }

    @Synchronized fun revoke(token: String) {
        seats.remove(token)
        entries.values.removeAll { it.target == token || it.sender == token }
        gone.values.removeAll { it.target == token || it.sender == token }
    }

    /** [self] is the caller's own key, or null for the owner's screen. */
    @Synchronized fun peers(self: String? = null): List<Peer> {
        val now = clock()
        return seats.filter { (_, it) -> it.registered || now - it.seen < PEER_MS }.map { (key, it) ->
            Peer(it.id, it.name, it.receiveUntil > now, key == self)
        }.sortedWith(compareBy({ it.name }, { it.id }))
    }

    @Synchronized fun send(sender: String?, to: String, text: String, key: String): Result {
        val now = clock()
        purge(now)
        if (!validText(text)) return Result("invalid_message")
        if (!validRequestId(key)) return Result("invalid_request_id")
        if (sender != null && sender !in seats) return Result("unsupported_identity")
        val target = seats.entries.singleOrNull { it.value.id == to } ?: return Result("unknown_recipient")
        entries.values.firstOrNull { it.sender == sender && it.key == key }?.let {
            return if (it.target == target.key && it.note.text == text) state(it) else Result("request_id_reused")
        }
        // Email-like (owner 2026-12-12): a recipient that is not polling right now still gets the
        // message queued; it is fetched on its next receive. Readiness is shown, never a refusal.
        if (entries.size >= 256 || entries.values.count { it.target == target.key && !it.delivered } >= 16)
            return Result("mailbox_full")
        val note = Note(UUID.randomUUID().toString(), sender?.let { seats[it]?.name } ?: "기기 소유자", text, now,
            fromId = sender?.let { seats[it]?.id })
        val entry = Entry(sender, target.key, note, key)
        entries[note.id] = entry
        return state(entry)
    }

    /** A device-generated event, queued for the exact opening session even between polls. */
    @Synchronized fun controlReturned(token: String, session: String, slot: Int): Result {
        val now = clock()
        purge(now)
        if (session.isBlank() || slot !in 1..9 || token !in seats) return Result("unknown_recipient")
        if (entries.size >= 256 || entries.values.count { it.target == token && !it.delivered } >= 16)
            return Result("mailbox_full")
        val id = UUID.randomUUID().toString()
        val note = Note(id, "AppBot", "브라우저 제어권이 돌아왔어요. 탭 $slot.", now, slot)
        val entry = Entry(null, token, note, id, receiverSession = session)
        entries[id] = entry
        return state(entry)
    }

    private fun Entry.isFor(token: String, session: String?): Boolean =
        target == token && (receiverSession == null || receiverSession == session)

    /**
     * Without [subscriber], a message is pending until anyone on the pairing acknowledges it. A named subscriber
     * sees every message it has not acknowledged itself, so one AI's ack never hides a message from another AI
     * that shares the same credential. A message someone already acknowledged before this subscriber first
     * appeared is not replayed to it. The name is a label, not authentication: anyone holding the credential can
     * use any name, and senders still address only the pairing.
     */
    @Synchronized fun receive(token: String, session: String? = null, subscriber: String? = null): List<Note> {
        val now = clock()
        val seat = seats[token] ?: return emptyList()
        seat.seen = now
        seat.receiveUntil = now + LEASE_MS
        purge(now)
        val sub = subscriber?.let { join(seat, it, now) }
        return entries.values.filter { it.isFor(token, session) && it.pendingFor(subscriber, sub) }.map {
            it.fetched = true
            subscriber?.let(it.fetchedBy::add)
            it.note
        }
    }

    private fun join(seat: Seat, name: String, now: Long): Subscriber {
        val sub = seat.subscribers.getOrPut(name) { Subscriber(now, now) }
        sub.seen = now
        while (seat.subscribers.size > MAX_SUBSCRIBERS)
            seat.subscribers.remove(seat.subscribers.minByOrNull { it.value.seen }!!.key)
        return sub
    }

    private fun Entry.pendingFor(name: String?, sub: Subscriber?): Boolean =
        if (name == null || sub == null) !delivered
        else name !in ackedBy && (!delivered || note.createdAt >= sub.joined)

    @Synchronized fun disconnect(pairingId: String) {
        seats[pairingId]?.receiveUntil = Long.MIN_VALUE
    }

    @Synchronized fun disconnectReceivers() {
        seats.values.forEach { it.receiveUntil = Long.MIN_VALUE }
    }

    @Synchronized fun pending(token: String, session: String? = null): Int {
        purge(clock())
        return entries.values.count { it.isFor(token, session) && !it.delivered }
    }

    @Synchronized fun ack(token: String, id: String, session: String? = null, subscriber: String? = null): Result {
        purge(clock())
        val e = entries[id]?.takeIf { it.isFor(token, session) && (subscriber?.let(it.fetchedBy::contains) ?: it.fetched) }
            ?: return gone[id]?.takeIf { it.target == token }?.let { Result(it.state, id) } ?: Result("not_found")
        e.delivered = true
        subscriber?.let(e.ackedBy::add)
        return state(e)
    }

    /**
     * A message keeps its final state after retention ends: a delivered one stays "delivered", and one nobody
     * acknowledged in time reads "expired" instead of looking as if it never existed.
     */
    @Synchronized fun status(sender: String?, id: String): Result {
        purge(clock())
        return entries[id]?.takeIf { it.sender == sender }?.let(::state)
            ?: gone[id]?.takeIf { it.sender == sender }?.let { Result(it.state, id) }
            ?: Result("not_found")
    }

    private fun purge(now: Long) {
        val it = entries.values.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now - e.note.createdAt < RETAIN_MS) continue
            it.remove()
            gone[e.note.id] = Gone(e.sender, e.target, if (e.delivered) "delivered" else "expired")
        }
        while (gone.size > MAX_GONE) gone.remove(gone.keys.first())
    }
    private fun state(e: Entry) = Result(if (e.delivered) "delivered" else "queued", e.note.id)

    companion object {
        /** In Unicode code points, the unit JSON Schema's maxLength counts, so the tool schema and this check agree. */
        const val MAX_TEXT = 1000
        private const val MAX_GONE = 512
        private const val MAX_SUBSCRIBERS = 8
        private val REQUEST_ID = Regex("[A-Za-z0-9_-]{1,64}")
        const val REQUEST_ID_PATTERN = "^[A-Za-z0-9_-]{1,64}$"

        fun textLength(text: String) = text.codePointCount(0, text.length)
        fun validText(text: String) = text.isNotBlank() && textLength(text) <= MAX_TEXT && '\u0000' !in text
        fun validRequestId(key: String) = REQUEST_ID.matches(key)
        /** Subscriber names follow the request ID rule. */
        fun validSubscriber(name: String) = REQUEST_ID.matches(name)
        internal const val LEASE_MS = 45_000L
        internal const val RETAIN_MS = 86_400_000L
        private const val PEER_MS = 300_000L
    }
}
