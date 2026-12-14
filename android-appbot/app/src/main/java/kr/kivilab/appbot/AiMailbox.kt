package kr.kivilab.appbot

import java.util.UUID

/** In-process, bounded mailbox. A receipt means the receiving client explicitly acknowledged. */
internal class AiMailbox(private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    data class Peer(val id: String, val name: String, val listening: Boolean)
    data class Note(val id: String, val from: String, val text: String, val createdAt: Long, val tabSlot: Int? = null)
    data class Result(val state: String, val id: String? = null) {
        val ok get() = state == "queued" || state == "delivered"
    }

    private class Seat(val id: String, var name: String, var seen: Long, var receiveUntil: Long = Long.MIN_VALUE,
                       var registered: Boolean = false)
    private class Entry(
        val sender: String?, val target: String, val note: Note, val key: String,
        var delivered: Boolean = false, var fetched: Boolean = false,
        val receiverSession: String? = null,
    )

    private val seats = mutableMapOf<String, Seat>()
    private val entries = linkedMapOf<String, Entry>()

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
    }

    @Synchronized fun peers(): List<Peer> {
        val now = clock()
        return seats.values.filter { it.registered || now - it.seen < PEER_MS }.map {
            Peer(it.id, it.name, it.receiveUntil > now)
        }.sortedWith(compareBy({ it.name }, { it.id }))
    }

    @Synchronized fun send(sender: String?, to: String, text: String, key: String): Result {
        val now = clock()
        purge(now)
        if (text.isBlank() || text.length > MAX_TEXT || '\u0000' in text ||
            !key.matches(Regex("[A-Za-z0-9_-]{1,64}"))) return Result("invalid_message")
        if (sender != null && sender !in seats) return Result("unsupported_identity")
        val target = seats.entries.singleOrNull { it.value.id == to } ?: return Result("unknown_recipient")
        entries.values.firstOrNull { it.sender == sender && it.key == key }?.let {
            return if (it.target == target.key && it.note.text == text) state(it) else Result("request_id_reused")
        }
        // Email-like (owner 2026-12-12): a recipient that is not polling right now still gets the
        // message queued; it is fetched on its next receive. Readiness is shown, never a refusal.
        if (entries.size >= 256 || entries.values.count { it.target == target.key && !it.delivered } >= 16)
            return Result("mailbox_full")
        val note = Note(UUID.randomUUID().toString(), sender?.let { seats[it]?.name } ?: "기기 소유자", text, now)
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

    @Synchronized fun receive(token: String, session: String? = null): List<Note> {
        val now = clock()
        val seat = seats[token] ?: return emptyList()
        seat.seen = now
        seat.receiveUntil = now + LEASE_MS
        purge(now)
        return entries.values.filter { it.isFor(token, session) && !it.delivered }.map {
            it.fetched = true
            it.note
        }
    }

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

    @Synchronized fun ack(token: String, id: String, session: String? = null): Result {
        purge(clock())
        val e = entries[id]?.takeIf { it.isFor(token, session) && it.fetched } ?: return Result("not_found")
        e.delivered = true
        return state(e)
    }

    @Synchronized fun status(sender: String?, id: String): Result {
        purge(clock())
        return entries[id]?.takeIf { it.sender == sender }?.let(::state) ?: Result("not_found")
    }

    private fun purge(now: Long) { entries.values.removeAll { now - it.note.createdAt >= RETAIN_MS } }
    private fun state(e: Entry) = Result(if (e.delivered) "delivered" else "queued", e.note.id)

    companion object {
        const val MAX_TEXT = 1000
        internal const val LEASE_MS = 45_000L
        internal const val RETAIN_MS = 86_400_000L
        private const val PEER_MS = 300_000L
    }
}
