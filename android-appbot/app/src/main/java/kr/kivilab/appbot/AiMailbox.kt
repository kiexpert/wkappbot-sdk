package kr.kivilab.appbot

import java.util.UUID

/**
 * In-process, bounded mailbox. A receipt means the receiving client explicitly acknowledged.
 *
 * Seats (owner 2026-12-14: a subscription lets the AIs connected to the app notify each other):
 *  - a pairing seat per credential (named token or OAuth pairing), addressed by its pairingId;
 *  - a subscription seat per server-verified MCP session that called receive on that pairing,
 *    addressed by a fresh random id. Several AIs sharing one bearer (e.g. the default token) are
 *    therefore separately addressable once they subscribe; the session id itself is never shown
 *    or used as an address, and only the session it was minted for can fetch or ack a message
 *    sent to its seat.
 * A message to a pairing seat is for any receiver on that pairing except the exact sender
 * (same pairing and same session), so an AI never fetches its own note back.
 */
internal class AiMailbox(private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    data class Peer(val id: String, val name: String, val listening: Boolean, val wake: Boolean = false)
    /** [fromId] is the sender's listed recipient id, so a receiver can answer; null for the device owner and for device notices. */
    data class Note(val id: String, val from: String, val text: String, val createdAt: Long, val tabSlot: Int? = null, val kind: String? = null, val fromId: String? = null)
    data class Result(val state: String, val id: String? = null) {
        val ok get() = state == "queued" || state == "delivered"
    }

    private class Seat(val id: String, val owner: String, val session: String?, var name: String, var seen: Long,
                       var receiveUntil: Long = Long.MIN_VALUE, var wake: WakeTarget? = null)
    private class Entry(
        val sender: String?, val target: String, val note: Note, val key: String,
        var delivered: Boolean = false, var fetched: Boolean = false,
        val receiverSession: String? = null, val senderSession: String? = null,
    )

    private val seats = mutableMapOf<String, Seat>()
    private val entries = linkedMapOf<String, Entry>()
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val arrivals = Object() as java.lang.Object

    private fun seatKey(owner: String, session: String?) = if (session == null) owner else "$owner\u0000$session"

    @Synchronized fun seen(token: String, name: String, address: String = UUID.randomUUID().toString()) {
        val now = clock()
        val seat = seats.getOrPut(token) { Seat(address, token, null, name, now) }
        seat.seen = now
        seat.name = name
    }

    /** Keeps an existing subscription seat in the directory; never creates one (only receive subscribes). */
    @Synchronized fun touch(token: String, session: String?) {
        if (session != null) seats[seatKey(token, session)]?.seen = clock()
    }

    /** Delivery counters (item 15): messages handed to a recipient, and messages it acknowledged. */
    @Volatile var fetchedCount = 0; private set
    @Volatile var ackedCount = 0; private set

    /**
     * Auto-register an MCP session of an ALREADY PAIRED credential as its own recipient (listed in ai_list, addressable by ai_send)
     * without subscribing it: no receive lease, so canReceive stays honest. Never creates a pairing seat (the owner approves those).
     */
    @Synchronized fun register(token: String, session: String, label: String) {
        if (token !in seats) return
        val now = clock()
        val seat = seats.getOrPut(seatKey(token, session)) { Seat(UUID.randomUUID().toString(), token, session, "", now) }
        if (seat.name.isEmpty()) seat.name = subscriberName(label, seat.id)
        seat.seen = now
    }

    /** Pending messages of a registered session, handed over with its next tool result (no lease change). Acknowledge with ai_ack. */
    @Synchronized fun collect(token: String, session: String, alsoSession: String? = null): List<Note> {
        purge(clock())
        if (seats[seatKey(token, session)] == null) return emptyList()
        return entries.values.filter { it.isForSeat(token, session, alsoSession) && !it.delivered }.map {
            if (!it.fetched) fetchedCount++
            it.fetched = true
            it.note
        }
    }

    @Synchronized fun revoke(token: String) {
        seats.values.removeAll { it.owner == token }
        entries.values.removeAll { it.target == token || it.sender == token }
    }

    @Synchronized fun peers(): List<Peer> {
        val now = clock()
        val listening = seats.values.filter { it.receiveUntil > now }.map { it.owner }.toSet()
        // A seat with a wake target stays listed after it stops polling: it can be reached by typing into its app.
        return seats.values.filter { now - it.seen < PEER_MS || (it.wake != null && now - it.seen < RETAIN_MS) }.map {
            // A pairing seat is fetched by any receiver on that pairing, so any live lease there counts.
            val ready = if (it.session == null) it.owner in listening else it.receiveUntil > now
            Peer(it.id, it.name, ready, it.wake != null)
        }.sortedWith(compareBy({ it.name }, { it.id }))
    }

    @Synchronized fun send(sender: String?, to: String, text: String, key: String, senderSession: String? = null, kind: String? = null): Result {
        val now = clock()
        purge(now)
        if (text.isBlank() || text.length > MAX_TEXT || '\u0000' in text ||
            !key.matches(Regex("[A-Za-z0-9_-]{1,64}"))) return Result("invalid_message")
        if (sender != null && sender !in seats) return Result("unsupported_identity")
        val target = seats.values.singleOrNull { it.id == to } ?: return Result("unknown_recipient")
        entries.values.firstOrNull { it.sender == sender && it.key == key }?.let {
            return if (it.target == target.owner && it.receiverSession == target.session && it.note.text == text) state(it)
                else Result("request_id_reused")
        }
        // Email-like (owner 2026-12-12): a recipient that is not polling right now still gets the
        // message queued; it is fetched on its next receive. Readiness is shown, never a refusal.
        if (entries.size >= 256 || entries.values.count { it.target == target.owner &&
                it.receiverSession == target.session && !it.delivered } >= 16)
            return Result("mailbox_full")
        val origin = sender?.let { seats[seatKey(it, senderSession)] ?: seats[it] }
        val note = Note(UUID.randomUUID().toString(), origin?.name ?: "기기 소유자", text, now, kind = kind, fromId = origin?.id)
        val entry = Entry(sender, target.owner, note, key, receiverSession = target.session,
            senderSession = senderSession.takeIf { sender != null })
        entries[note.id] = entry
        wake()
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
        wake()
        return state(entry)
    }

    /** A device-generated notice (task_done, task_failed ...) for the exact session that started the work; survives between polls. */
    @Synchronized fun notice(token: String, session: String?, kind: String, text: String): Result {
        val now = clock()
        purge(now)
        val id = UUID.randomUUID().toString()
        val entry = Entry(null, token, Note(id, "AppBot", text.take(MAX_TEXT), now, kind = kind), id, receiverSession = session)
        entries[id] = entry
        wake()
        return state(entry)
    }

    /** [isFor] for a seat, plus notices addressed to the caller's raw MCP session ([alsoSession]): a session-bound client reads them through ai_recv too. */
    private fun Entry.isForSeat(token: String, session: String?, alsoSession: String?): Boolean =
        isFor(token, session) || (alsoSession != null && target == token && receiverSession == alsoSession)

    private fun Entry.isFor(token: String, session: String?): Boolean = target == token && when {
        receiverSession != null -> receiverSession == session
        else -> !(sender == token && senderSession == session)
    }

    /**
     * Opt in (renew the receive lease) and fetch pending messages. A call carrying a verified
     * session subscribes that session: it gets its own seat, shown as [label]. With [waitMs] > 0
     * the call blocks until a message for it arrives or the wait ends (long poll, capped at
     * [MAX_WAIT_MS]); callers may keep several such calls in flight.
     */
    fun receive(token: String, session: String? = null, label: String? = null, waitMs: Long = 0, wake: WakeTarget? = null, alsoSession: String? = null): List<Note> {
        val deadline = clock() + waitMs.coerceIn(0, MAX_WAIT_MS)
        while (true) {
            val notes = fetch(token, session, label, wake, alsoSession) ?: return emptyList()
            val left = deadline - clock()
            if (notes.isNotEmpty() || left <= 0) return notes
            synchronized(arrivals) { arrivals.wait(left.coerceAtMost(WAIT_SLICE_MS)) }
        }
    }

    @Synchronized private fun fetch(token: String, session: String?, label: String?, wake: WakeTarget?, alsoSession: String? = null): List<Note>? {
        val now = clock()
        val pairing = seats[token] ?: return null
        pairing.seen = now
        val seat = if (session == null) pairing else seats.getOrPut(seatKey(token, session)) {
            Seat(UUID.randomUUID().toString(), token, session, "", now)
        }
        if (seat !== pairing && (label != null || seat.name.isEmpty())) seat.name = subscriberName(label ?: pairing.name, seat.id)
        seat.seen = now
        seat.receiveUntil = now + LEASE_MS
        if (wake != null) seat.wake = wake
        purge(now)
        return entries.values.filter { it.isForSeat(token, session, alsoSession) && !it.delivered }.map {
            if (!it.fetched) fetchedCount++
            it.fetched = true
            it.note
        }
    }

    /** Seats with a live receive lease right now: (pairing id, subscription seat key or null for the pairing's own seat). Never message text. */
    @Synchronized fun listeningSeats(): List<Pair<String, String?>> {
        val now = clock()
        return seats.values.filter { it.receiveUntil > now }.map { it.owner to it.session }.distinct()
    }

    /** Notices of [kind] that were queued and not yet fetched by their recipient (the stop notice is best effort: it can wait for this to reach 0, bounded). */
    @Synchronized fun unfetched(kind: String): Int = entries.values.count { it.note.kind == kind && !it.fetched }

    @Synchronized fun disconnect(pairingId: String) {
        seats.values.filter { it.owner == pairingId }.forEach { it.receiveUntil = Long.MIN_VALUE }
    }

    @Synchronized fun disconnectReceivers() {
        seats.values.forEach { it.receiveUntil = Long.MIN_VALUE }
    }

    @Synchronized fun pending(token: String, session: String? = null, alsoSession: String? = null): Int {
        purge(clock())
        return entries.values.count { it.isForSeat(token, session, alsoSession) && !it.delivered }
    }

    @Synchronized fun ack(token: String, id: String, session: String? = null, alsoSession: String? = null): Result {
        purge(clock())
        val e = entries[id]?.takeIf { it.isForSeat(token, session, alsoSession) && it.fetched } ?: return Result("not_found")
        if (!e.delivered) ackedCount++
        e.delivered = true
        return state(e)
    }

    @Synchronized fun status(sender: String?, id: String): Result {
        purge(clock())
        return entries[id]?.takeIf { it.sender == sender }?.let(::state) ?: Result("not_found")
    }

    /** The wake target of recipient [to] when it exists and the recipient is not polling right now, else null. */
    @Synchronized fun wakeFor(to: String): WakeTarget? {
        val seat = seats.values.singleOrNull { it.id == to } ?: return null
        val target = seat.wake ?: return null
        val now = clock()
        val ready = if (seat.session == null) seats.values.any { it.owner == seat.owner && it.receiveUntil > now } else seat.receiveUntil > now
        return if (ready) null else target
    }

    private fun wake() = synchronized(arrivals) { arrivals.notifyAll() }

    private fun purge(now: Long) {
        entries.values.removeAll { now - it.note.createdAt >= RETAIN_MS }
        // Subscription seats are bounded: drop stale ones, then the least recently seen beyond the cap.
        seats.values.removeAll { it.session != null && now - it.seen >= RETAIN_MS }
        val subs = seats.values.filter { it.session != null }
        if (subs.size > MAX_SUBSCRIBERS) subs.sortedBy { it.seen }.take(subs.size - MAX_SUBSCRIBERS)
            .forEach { stale -> seats.values.remove(stale) }
    }
    private fun state(e: Entry) = Result(if (e.delivered) "delivered" else "queued", e.note.id)

    companion object {
        const val MAX_TEXT = 1000
        internal const val LEASE_MS = 45_000L
        internal const val RETAIN_MS = 86_400_000L
        /** Long-poll cap: the remote Device Bridge reads each loopback reply with a 20 s timeout. */
        const val MAX_WAIT_MS = 15_000L
        private const val WAIT_SLICE_MS = 1_000L
        private const val PEER_MS = 300_000L
        private const val MAX_SUBSCRIBERS = 64

        /** Display name only, never identity. The id prefix tells same-named subscribers apart. */
        fun subscriberName(label: String, id: String): String {
            val clean = label.filter { !it.isISOControl() }.trim().take(60).ifEmpty { "AI" }
            return "$clean (${id.take(4)})"
        }
    }
}
