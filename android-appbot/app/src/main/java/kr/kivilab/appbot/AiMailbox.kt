package kr.kivilab.appbot

import java.security.MessageDigest
import java.util.UUID

/** In-process, bounded mailbox. A receipt means the receiving client explicitly acknowledged. */
internal class AiMailbox(private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    /** [self] marks the caller's own entry, so an AI can tell itself apart from same-named pairings. */
    data class Peer(val id: String, val name: String, val listening: Boolean, val self: Boolean = false,
                    val subscribers: List<Listener> = emptyList())
    /** A named reader of a pairing that a sender can address directly. */
    data class Listener(val name: String, val listening: Boolean)
    /** What one receive returned; [error] is set instead of messages when the call was refused. */
    data class Inbox(val notes: List<Note>, val error: String? = null, val retryAfterSeconds: Int = 0)
    /** [fromId] is the sender's recipientId, so a receiver can reply; null for the owner and device events. */
    data class Note(val id: String, val from: String, val text: String, val createdAt: Long, val tabSlot: Int? = null,
                    val fromId: String? = null)
    data class Result(val state: String, val id: String? = null) {
        val ok get() = state == "queued" || state == "delivered"
    }

    /** A named reader of one pairing: AIs that share a credential each keep their own read position. */
    private class Subscriber(val joined: Long, var seen: Long, var holder: String? = null)
    private class Seat(val id: String, var name: String, var seen: Long, var receiveUntil: Long = Long.MIN_VALUE,
                       var registered: Boolean = false) {
        val subscribers = linkedMapOf<String, Subscriber>()
    }
    private class Entry(
        val sender: String?, val target: String, val note: Note, val key: String,
        var delivered: Boolean = false, var fetched: Boolean = false,
        val receiverSession: String? = null,
        /** Set when the sender addressed one subscriber of the pairing: nobody else on it gets the message. */
        val toSubscriber: String? = null,
    ) {
        val fetchedBy = mutableSetOf<String>()
        val ackedBy = mutableSetOf<String>()
    }

    /** What a sender or receiver still needs to know about a message after it left the mailbox. */
    private class Gone(val sender: String?, val target: String, val state: String, val key: String,
                       val textDigest: String, val toSubscriber: String?) {
        constructor(e: Entry, state: String) :
            this(e.sender, e.target, state, e.key, digest(e.note.text), e.toSubscriber)
    }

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
            Peer(it.id, it.name, it.receiveUntil > now, key == self, it.subscribers.filter { (_, sub) ->
                now - sub.seen < PEER_MS }.map { (name, sub) -> Listener(name, now - sub.seen < LEASE_MS) }.sortedBy { it.name })
        }.sortedWith(compareBy({ it.name }, { it.id }))
    }

    /** [subscriber] addresses one named reader of the pairing (see [peers]); without it, the whole pairing. */
    @Synchronized fun send(sender: String?, to: String, text: String, key: String, subscriber: String? = null): Result {
        val now = clock()
        purge(now)
        if (!validText(text)) return Result("invalid_message")
        if (!validRequestId(key)) return Result("invalid_request_id")
        if (sender != null && sender !in seats) return Result("unsupported_identity")
        val target = seats.entries.singleOrNull { it.value.id == to } ?: return Result("unknown_recipient")
        // An exact retry answers with the original message and its state, also after it left the mailbox,
        // so a retry of an expired or delivered message is never queued a second time.
        entries.values.firstOrNull { it.sender == sender && it.key == key }?.let {
            return if (it.target == target.key && it.note.text == text && it.toSubscriber == subscriber) state(it)
                else Result("request_id_reused")
        }
        gone.entries.firstOrNull { it.value.sender == sender && it.value.key == key }?.let { (id, g) ->
            return if (g.target == target.key && g.textDigest == digest(text) && g.toSubscriber == subscriber)
                Result(g.state, id) else Result("request_id_reused")
        }
        if (subscriber != null && subscriber !in target.value.subscribers) return Result("unknown_subscriber")
        // Email-like (owner 2026-12-12): a recipient that is not polling right now still gets the
        // message queued; it is fetched on its next receive. Readiness is shown, never a refusal.
        // Mail addressed to one subscriber has its own 16 slots, so a subscriber that went away can
        // fill only its own queue and never block mail to the rest of the pairing.
        if (entries.size >= 256 || entries.values.count {
                it.target == target.key && !it.delivered && it.toSubscriber == subscriber } >= MAX_PENDING)
            return Result("mailbox_full")
        val note = Note(UUID.randomUUID().toString(), sender?.let { seats[it]?.name } ?: "기기 소유자", text, now,
            fromId = sender?.let { seats[it]?.id })
        val entry = Entry(sender, target.key, note, key, toSubscriber = subscriber)
        entries[note.id] = entry
        return state(entry)
    }

    /** A device-generated event, queued for the exact opening session even between polls. */
    @Synchronized fun controlReturned(token: String, session: String, slot: Int): Result {
        val now = clock()
        purge(now)
        if (session.isBlank() || slot !in 1..9 || token !in seats) return Result("unknown_recipient")
        if (entries.size >= 256 || entries.values.count {
                it.target == token && !it.delivered && it.toSubscriber == null } >= MAX_PENDING)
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
     * appeared is not replayed to it. A sender may address one subscriber; then only that subscriber gets it.
     *
     * While one MCP session is receiving under a name, another session using the same name is refused with
     * "subscriber_in_use" until the holder has been quiet for one receive lease (45 s), so two AIs cannot
     * silently split one name's messages. The name is still a label, not authentication: anyone holding the
     * credential can take a free name.
     */
    @Synchronized fun inbox(token: String, session: String? = null, subscriber: String? = null): Inbox {
        val now = clock()
        val seat = seats[token] ?: return Inbox(emptyList())
        purge(now)
        val sub = subscriber?.let { name ->
            busy(seat, name, session, now)?.let { return Inbox(emptyList(), "subscriber_in_use", it) }
            join(seat, name, session, now) ?: return Inbox(emptyList(), "too_many_subscribers", retryAfter(seat, now))
        }
        seat.seen = now
        seat.receiveUntil = now + LEASE_MS
        return Inbox(entries.values.filter { it.isFor(token, session) && it.pendingFor(subscriber, sub) }.map {
            it.fetched = true
            subscriber?.let(it.fetchedBy::add)
            it.note
        })
    }

    @Synchronized fun receive(token: String, session: String? = null, subscriber: String? = null): List<Note> =
        inbox(token, session, subscriber).notes

    /** Seconds until another session's hold on [name] lapses, or null when [session] may use it now. */
    private fun busy(seat: Seat, name: String, session: String?, now: Long): Int? {
        val sub = seat.subscribers[name] ?: return null
        if (sub.holder == null || sub.holder == session || now - sub.seen >= LEASE_MS) return null
        return ((sub.seen + LEASE_MS - now + 999) / 1000).toInt()
    }

    private fun retryAfter(seat: Seat, now: Long): Int =
        ((seat.subscribers.values.minOf { it.seen } + LEASE_MS - now + 999) / 1000).toInt().coerceAtLeast(1)

    /** Null when the pairing already has [MAX_SUBSCRIBERS] names in use; only names quiet for a lease are dropped. */
    private fun join(seat: Seat, name: String, session: String?, now: Long): Subscriber? {
        seat.subscribers[name]?.let { it.seen = now; it.holder = session; return it }
        if (seat.subscribers.size >= MAX_SUBSCRIBERS) {
            val idle = seat.subscribers.entries.filter { now - it.value.seen >= LEASE_MS }.minByOrNull { it.value.seen }
                ?: return null
            seat.subscribers.remove(idle.key)
            expireAddressedTo(seat, idle.key)
        }
        return Subscriber(now, now, session).also { seat.subscribers[name] = it }
    }

    /** Mail only a dropped subscriber could have read now reads "expired" to its sender instead of waiting 24 h. */
    private fun expireAddressedTo(seat: Seat, name: String) {
        val token = seats.entries.firstOrNull { it.value === seat }?.key ?: return
        val it = entries.values.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.target != token || e.toSubscriber != name || e.delivered) continue
            it.remove()
            gone[e.note.id] = Gone(e, "expired")
        }
    }

    private fun Entry.pendingFor(name: String?, sub: Subscriber?): Boolean =
        if (name == null || sub == null) !delivered && toSubscriber == null
        else (toSubscriber == null || toSubscriber == name) &&
            name !in ackedBy && (!delivered || note.createdAt >= sub.joined)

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
        val now = clock()
        purge(now)
        val seat = seats[token]
        if (subscriber != null && seat != null && busy(seat, subscriber, session, now) != null)
            return Result("subscriber_in_use")
        val e = entries[id]?.takeIf { it.isFor(token, session) &&
            (subscriber?.let(it.fetchedBy::contains) ?: (it.fetched && it.toSubscriber == null)) }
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
            gone[e.note.id] = Gone(e, if (e.delivered) "delivered" else "expired")
        }
        while (gone.size > MAX_GONE) gone.remove(gone.keys.first())
    }
    private fun state(e: Entry) = Result(if (e.delivered) "delivered" else "queued", e.note.id)

    companion object {
        /** In Unicode code points, the unit JSON Schema's maxLength counts, so the tool schema and this check agree. */
        const val MAX_TEXT = 1000
        private const val MAX_GONE = 512

        /** SHA-256 of the text, so a retry is matched on the text itself and not on a 32-bit hashCode. */
        private fun digest(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        private const val MAX_PENDING = 16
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
