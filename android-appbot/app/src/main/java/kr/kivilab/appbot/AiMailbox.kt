package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Bounded mailbox. A receipt means the receiving client explicitly acknowledged. What is still queued survives a restart of the
 * app through [snapshot] and [restore] ([AiMailboxFile] on the phone).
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
    data class Peer(val id: String, val name: String, val listening: Boolean, val wake: Boolean = false,
                    val wakeStatus: String? = null, val registered: Boolean = false)
    /** [fromId] is the sender's listed recipient id, so a receiver can answer; null for the device owner and for device notices. */
    data class Note(val id: String, val from: String, val text: String, val createdAt: Long, val tabSlot: Int? = null, val kind: String? = null, val fromId: String? = null)
    data class Result(val state: String, val id: String? = null, val fetched: Boolean = false) {
        val ok get() = state == "queued" || state == "delivered"
    }

    private class Seat(val id: String, val owner: String, val session: String?, var name: String, var seen: Long,
                       var receiveUntil: Long = Long.MIN_VALUE, var wake: WakeTarget? = null,
                       var wakeStatus: String? = null, var registered: Boolean = false)
    private class Entry(
        val sender: String?, val target: String, val note: Note, val key: String,
        var delivered: Boolean = false, var fetched: Boolean = false,
        val receiverSession: String? = null, val senderSession: String? = null,
    )

    private val seats = mutableMapOf<String, Seat>()
    private val entries = linkedMapOf<String, Entry>()
    /** Ids that reached the end of the retention, with their sender, so [status] can tell "too old" from "never existed". Newest 256, not kept over a restart. */
    private val expired = linkedMapOf<String, String?>()
    /** Session-seat ids whose seat ended (retention or the seat cap), so a send can tell "expired" from "never existed". Newest 256, not kept over a restart. */
    private val retired = LinkedHashSet<String>()
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val arrivals = Object() as java.lang.Object

    /** Told after a change that [snapshot] would show; called with the mailbox lock held, so it must only schedule the write. */
    @Volatile var onChange: (() -> Unit)? = null

    /** Wake targets of pairings (callers without a session) read by [restore], held until that pairing gets its seat again. */
    private val restoredWakes = HashMap<String, WakeTarget>()

    private fun seatKey(owner: String, session: String?) = if (session == null) owner else "$owner\u0000$session"

    @Synchronized fun seen(token: String, name: String, address: String = UUID.randomUUID().toString()) {
        val now = clock()
        val seat = seats.getOrPut(token) { Seat(address, token, null, name, now, wake = restoredWakes.remove(token)) }
        seat.seen = now
        seat.name = name
    }

    /**
     * Every pairing registered on this phone is a recipient, also one that has not called for long or since the app started:
     * without this nobody could address it. Listed never means ready: canReceive still needs its own live receive lease.
     */
    @Synchronized fun sync(registered: List<AiPairing>) {
        val ids = registered.mapTo(HashSet()) { it.id }
        seats.forEach { (key, seat) -> seat.registered = key in ids }
        for (p in registered) seats.getOrPut(p.id) { Seat(p.id, p.id, null, p.name, clock() - PEER_MS, wake = restoredWakes.remove(p.id)) }
            .apply { this.registered = true; name = p.name }
    }

    /** The recipient id a caller is listed under: its subscription seat, else its pairing's seat. */
    @Synchronized fun addressOf(token: String, session: String?): String? =
        (seats[seatKey(token, session)] ?: seats[token])?.id

    /**
     * Who a recipient id belongs to right now: (owner pairing id, subscription session or null), or
     * null when no live seat has that id (discarded/unknown, or ambiguous). Stale seats are purged
     * first, so an address of a seat past its retention is never reported as live.
     */
    @Synchronized fun seatOwner(id: String): Pair<String, String?>? {
        purge(clock())
        val matches = seats.values.filter { it.id == id }
        if (matches.size != 1) return null
        return matches[0].owner to matches[0].session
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
        if (seat.name.isEmpty()) { seat.name = subscriberName(label, seat.id); onChange?.invoke() }
        seat.seen = now
    }

    /** Pending messages of a registered session, handed over with its next tool result (no lease change). Acknowledge with ai_ack. Notices addressed to the raw MCP session ([alsoSession]) ride along. */
    @Synchronized fun collect(token: String, session: String, alsoSession: String? = null): List<Note> {
        purge(clock())
        if (seats[seatKey(token, session)] == null) return emptyList()
        return entries.values.filter { it.isForSeat(token, session, alsoSession) && !it.delivered && it.note.kind != EVENT }.map {
            if (!it.fetched) fetchedCount++
            it.fetched = true
            it.note
        }
    }

    fun revoke(token: String) {
        synchronized(this) {
            seats.values.removeAll { it.owner == token }
            restoredWakes.remove(token)
            entries.values.removeAll { it.target == token || it.sender == token }
            expired.values.removeAll { it == token }
            onChange?.invoke()
        }
        onRevoked?.invoke(token)
    }

    /** Told the pairing id after [revoke]; called without the mailbox lock. */
    @Volatile var onRevoked: ((String) -> Unit)? = null

    @Synchronized fun peers(): List<Peer> {
        val now = clock()
        val listening = seats.values.filter { it.receiveUntil > now }.map { it.owner }.toSet()
        val senders = senders()
        val waiting = waitingSeats()
        // A seat with a wake target stays listed after it stops polling: it can be reached by typing into its app.
        // So does a seat still tied to a message: the sender of a retained message (its fromId is how a receiver
        // answers it) and a seat with an undelivered message waiting. A quiet seat with no such tie leaves the list
        // after the usual window. Ready recipients sort first so a listening one is never buried among quiet rows.
        return seats.values.filter {
            it.registered || now - it.seen < PEER_MS || (it.wake != null && now - it.seen < RETAIN_MS) ||
                (it.session != null && (it.id in senders || seatKey(it.owner, it.session) in waiting))
        }.map {
            // A pairing seat is fetched by any receiver on that pairing, so any live lease there counts.
            val ready = if (it.session == null) it.owner in listening else it.receiveUntil > now
            Peer(it.id, it.name, ready, it.wake != null, it.wakeStatus, it.registered)
        }.sortedWith(compareBy({ !it.listening }, { it.name }, { it.id }))
    }

    fun send(sender: String?, to: String, text: String, key: String, senderSession: String? = null, kind: String? = null): Result {
        // The mailbox lock is released before the callback: a listener takes its own locks and must never wait on ours.
        val (out, queued) = sendLocked(sender, to, text, key, senderSession, kind)
        queued?.let { (pairing, seat) -> onSent?.invoke(pairing, seat) }
        return out
    }

    /** [send] under the mailbox lock; returns the result and, for a newly queued message, (owner pairing, receiver seat key or null). */
    @Synchronized private fun sendLocked(sender: String?, to: String, text: String, key: String, senderSession: String?, kind: String?): Pair<Result, Pair<String, String?>?> {
        val now = clock()
        purge(now)
        if (text.isBlank() || !fits(text) || '\u0000' in text) return Result("invalid_message") to null
        if (!key.matches(Regex(REQUEST_ID))) return Result("invalid_request_id") to null
        if (sender != null && sender !in seats) return Result("unsupported_identity") to null
        val target = seats.values.singleOrNull { it.id == to }
            ?: return Result(if (to in retired) "recipient_expired" else "unknown_recipient") to null
        entries.values.firstOrNull { it.sender == sender && it.key == key }?.let {
            return (if (it.target == target.owner && it.receiverSession == target.session && it.note.text == text) state(it)
                else Result("request_id_reused")) to null
        }
        // Email-like (owner 2026-12-12): a recipient that is not polling right now still gets the
        // message queued; it is fetched on its next receive. Readiness is shown, never a refusal.
        if (entries.size >= MAX_ENTRIES || entries.values.count { it.target == target.owner &&
                it.receiverSession == target.session && !it.delivered } >= 16)
            return Result("mailbox_full") to null
        val origin = sender?.let { seats[seatKey(it, senderSession)] ?: seats[it] }
        val note = Note(UUID.randomUUID().toString(), origin?.name ?: "기기 소유자", text, now, kind = kind, fromId = origin?.id)
        val entry = Entry(sender, target.owner, note, key, receiverSession = target.session,
            senderSession = senderSession.takeIf { sender != null })
        entries[note.id] = entry
        onChange?.invoke()
        wake()
        return state(entry) to (target.owner to target.session)
    }

    /** A device-generated event, queued for the exact opening session even between polls. */
    @Synchronized fun controlReturned(token: String, session: String, slot: Int): Result {
        val now = clock()
        purge(now)
        if (session.isBlank() || slot !in 1..9 || token !in seats) return Result("unknown_recipient")
        if (entries.size >= MAX_ENTRIES || entries.values.count { it.target == token && !it.delivered } >= 16)
            return Result("mailbox_full")
        val id = UUID.randomUUID().toString()
        val note = Note(id, "AppBot", "브라우저 제어권이 돌아왔어요. 탭 $slot.", now, slot)
        val entry = Entry(null, token, note, id, receiverSession = session)
        entries[id] = entry
        wake()
        return state(entry)
    }

    /** A device-generated notice (task_done, task_failed ...) for the exact session that started the work; survives between polls. */
    fun notice(token: String, session: String?, kind: String, text: String): Result =
        queue(token, session, kind, text).also { onNotice?.invoke(token, session) }

    @Synchronized private fun queue(token: String, session: String?, kind: String, text: String): Result {
        val now = clock()
        purge(now)
        // a sector's answer is the work itself: a long one arrives whole, in numbered notices
        val texts = if (kind == "sector_answer" && text.length > MAX_TEXT) numbered(text) else listOf(text.take(MAX_TEXT))
        val added = texts.map { part ->
            val id = UUID.randomUUID().toString()
            Entry(null, token, Note(id, "AppBot", part, now, kind = kind), id, receiverSession = session).also { entries[id] = it }
        }
        wake()
        return state(added.first())
    }

    /**
     * A notice about something outside the phone, for every pairing shown as [name]. One [topic] within [JOIN_MS] is told once,
     * and at most [MAX_OUTSIDE] of them wait per pairing (the oldest goes). Returns how many pairings carry that name.
     */
    @Synchronized fun outside(name: String, kind: String, text: String, topic: String): Int {
        val now = clock()
        purge(now)
        val pairings = seats.values.filter { it.session == null && it.name == name }.map { it.owner }.distinct()
        for (pairing in pairings) {
            val waiting = entries.entries.filter { it.value.target == pairing && it.value.key.startsWith(OUTSIDE) && !it.value.delivered }
            if (waiting.any { it.value.key == OUTSIDE + topic && now - it.value.note.createdAt < JOIN_MS }) continue
            waiting.take((waiting.size - MAX_OUTSIDE + 1).coerceAtLeast(0)).map { it.key }.forEach { entries.remove(it) }
            val id = UUID.randomUUID().toString()
            entries[id] = Entry(null, pairing, Note(id, "AppBot", text.take(MAX_TEXT), now, kind = kind), OUTSIDE + topic)
        }
        if (pairings.isNotEmpty()) wake()
        return pairings.size
    }

    /** Exact registered pairing only; never names, never drop pending watches to make room. */
    @Synchronized fun outsidePairing(pairing: String, kind: String, text: String, topic: String): Boolean {
        val now=clock()
        purge(now)
        if(seats.values.none{it.session==null && it.registered && it.owner==pairing})return false
        if(entries.values.any{it.target==pairing && it.key==WATCH_OUTSIDE+topic})return true
        if(entries.size>=MAX_ENTRIES || entries.values.count{it.target==pairing && it.key.startsWith(WATCH_OUTSIDE) && !it.delivered}>=MAX_OUTSIDE)
            return false
        val id=UUID.randomUUID().toString()
        entries[id]=Entry(null,pairing,Note(id,"AppBot",text.take(MAX_TEXT),now,kind=kind),WATCH_OUTSIDE+topic)
        onChange?.invoke()
        wake()
        return true
    }

    /** Told (pairing, session or null) after a device notice was queued; called without the mailbox lock. */
    @Volatile var onNotice: ((String, String?) -> Unit)? = null

    /**
     * Told (owner pairing, receiver seat key or null for the pairing's own seat) after [send] queued a new AI message,
     * so an ai_send to a followed conversation reaches the same notice/bell wake path as a device notice. Called
     * without the mailbox lock. Idempotent replays and refusals tell nothing.
     */
    @Volatile var onSent: ((String, String?) -> Unit)? = null

    /** A device event for one session: at most [MAX_EVENTS] wait, the oldest goes. False when the pairing is gone. Wakes a waiting receive only. */
    fun event(token: String, session: String, text: String): Boolean {
        synchronized(this) {
            if (token !in seats) return false
            // The same total as every other message: at the limit the oldest event of anyone goes, else this one is not kept.
            if (entries.size >= MAX_ENTRIES) entries.entries.firstOrNull { it.value.note.kind == EVENT }?.key?.let { entries.remove(it) }
                ?: return false
            val waiting = entries.entries.filter { it.value.note.kind == EVENT && it.value.receiverSession == session && !it.value.delivered }
            waiting.take((waiting.size - MAX_EVENTS + 1).coerceAtLeast(0)).map { it.key }.forEach { entries.remove(it) }
        }
        queue(token, session, EVENT, text) // the caller decides about a wake
        return true
    }

    /** Device events waiting for this session; they are read with receive, never carried on another tool's result. */
    @Synchronized fun waitingEvents(token: String, session: String): Int {
        purge(clock())
        return entries.values.count { it.note.kind == EVENT && it.isForSeat(token, session, session) && !it.delivered }
    }

    /** True while this session's own receive lease is live. */
    @Synchronized fun polling(token: String, session: String): Boolean =
        seats[seatKey(token, session)]?.let { it.receiveUntil > clock() } == true

    /** Messages and events this session has not read yet. [alsoSession]: the raw MCP session id notices and events are addressed to. */
    @Synchronized fun waiting(token: String, session: String, alsoSession: String? = session): Int {
        purge(clock())
        return entries.values.count { it.isForSeat(token, session, alsoSession) && !it.fetched && !it.delivered }
    }

    /** [text] as `[i/n] ...` pieces of at most [MAX_TEXT]; past [MAX_PARTS] the last one says how much was cut. */
    private fun numbered(text: String): List<String> {
        val pieces = ArrayList<String>()
        var at = 0
        while (at < text.length && pieces.size < MAX_PARTS) {
            var end = minOf(at + MAX_TEXT - PART_HEAD, text.length)
            if (end < text.length && Character.isHighSurrogate(text[end - 1])) end--
            pieces.add(text.substring(at, end))
            at = end
        }
        if (at < text.length) {
            val note = " (${text.length - at + CUT_ROOM} more characters were cut)"
            pieces[pieces.lastIndex] = pieces.last().dropLast(CUT_ROOM) + note
        }
        return pieces.mapIndexed { i, piece -> "[${i + 1}/${pieces.size}] $piece" }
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
        if (seat !== pairing && (label != null || seat.name.isEmpty())) {
            val shown = subscriberName(label ?: pairing.name, seat.id)
            if (shown != seat.name) { seat.name = shown; onChange?.invoke() }
        }
        seat.seen = now
        seat.receiveUntil = now + LEASE_MS
        if (wake != null && wake != seat.wake) { seat.wake = wake; onChange?.invoke() }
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

    /** Counters for the precheck block only: no ids, names, targets or message text ever leave these. */
    @Synchronized fun recipientCount(): Int = peers().size
    @Synchronized fun activeLeaseCount(): Int = listeningSeats().size
    @Synchronized fun anyWakeTarget(): Boolean = seats.values.any { it.wake != null }

    /** True when recipient [id], or for a pairing's own recipient any session of that pairing, registered a wake target. */
    @Synchronized fun hasWake(id: String): Boolean {
        val seat = seats.values.singleOrNull { it.id == id } ?: return false
        return seat.wake != null || (seat.session == null && seats.values.any { it.owner == seat.owner && it.wake != null })
    }

    /**
     * The seat whose wake target serves a message to [seat]: its own, else for a pairing's own recipient the newest session of
     * that pairing that can read a message waiting there. So the sender of that message is never the one that is woken.
     */
    private fun wakeSeat(seat: Seat): Seat? {
        if (seat.wake != null) return seat
        if (seat.session != null) return null
        val open = entries.values.filter { it.receiverSession == null && !it.fetched && !it.delivered }
        return seats.values.filter { s -> s.owner == seat.owner && s.wake != null && open.any { it.isFor(s.owner, s.session) } }
            .maxByOrNull { it.seen }
    }
    @Synchronized fun queuedCount(): Int {
        purge(clock())
        return entries.values.count { !it.delivered }
    }

    /** Notices of [kind] that were queued and not yet fetched by their recipient (the stop notice is best effort: it can wait for this to reach 0, bounded). */
    @Synchronized fun unfetched(kind: String): Int = entries.values.count { it.note.kind == kind && !it.fetched }

    @Synchronized fun disconnect(pairingId: String) {
        seats.values.filter { it.owner == pairingId }.forEach { it.receiveUntil = Long.MIN_VALUE }
    }

    @Synchronized fun disconnectReceivers() {
        seats.values.forEach { it.receiveUntil = Long.MIN_VALUE }
    }

    @Synchronized fun pending(token: String, session: String? = null): Int {
        purge(clock())
        return entries.values.count { it.isFor(token, session) && !it.delivered }
    }

    @Synchronized fun ack(token: String, id: String, session: String? = null, alsoSession: String? = null): Result {
        purge(clock())
        val e = entries[id]?.takeIf { it.isForSeat(token, session, alsoSession) && it.fetched } ?: return Result("not_found")
        if (!e.delivered) { ackedCount++; e.delivered = true; onChange?.invoke() }
        return state(e)
    }

    @Synchronized fun status(sender: String?, id: String): Result {
        purge(clock())
        return entries[id]?.takeIf { it.sender == sender }?.let(::state)
            ?: Result(if (id in expired && expired[id] == sender) "expired" else "not_found")
    }

    /** One recipient as listed by [peers]: whether it is polling now and whether it has a wake target. Null when [to] is not a seat. */
    @Synchronized fun peer(to: String): Peer? {
        val now = clock()
        val seat = seats.values.singleOrNull { it.id == to } ?: return null
        val ready = if (seat.session == null) seats.values.any { it.owner == seat.owner && it.receiveUntil > now } else seat.receiveUntil > now
        return Peer(seat.id, seat.name, ready, wakeSeat(seat) != null, seat.wakeStatus, seat.registered)
    }

    /** The wake target of recipient [to] when it exists and the recipient is not polling right now, else null. */
    @Synchronized fun wakeFor(to: String): WakeTarget? {
        val seat = seats.values.singleOrNull { it.id == to } ?: return null
        val target = wakeSeat(seat)?.wake ?: return null
        val now = clock()
        val ready = if (seat.session == null) seats.values.any { it.owner == seat.owner && it.receiveUntil > now } else seat.receiveUntil > now
        return if (ready) null else target
    }

    /** The outcome code of the last wake of recipient [to], listed as `wakeStatus`. */
    @Synchronized fun noteWake(to: String, outcome: String) { seats.values.singleOrNull { it.id == to }?.wakeStatus = outcome }

    /** True while a message for recipient [to] is queued and not yet fetched. */
    @Synchronized fun hasPending(to: String): Boolean {
        val seat = seats.values.singleOrNull { it.id == to } ?: return false
        return entries.values.any { it.isFor(seat.owner, seat.session) && !it.fetched && !it.delivered }
    }

    /**
     * Ids of the notices nobody has acknowledged yet: the bell nudge's dedupe key. Without [seat] every undelivered entry
     * addressed to [pairing] counts; with [seat] (the mailbox seat key, and for a session-addressed notice its raw MCP
     * session as [alsoSession]) only what that seat can fetch counts. Read-only; no message text. See [AiBellNudge].
     */
    @Synchronized fun unackedIds(pairing: String, seat: String? = null, alsoSession: String? = null): List<String> {
        purge(clock())
        val open = entries.values.filter { !it.delivered }
        val mine = if (seat == null) open.filter { it.target == pairing } else open.filter { it.isForSeat(pairing, seat, alsoSession) }
        return mine.map { it.note.id }
    }

    /**
     * The AI messages and the recipients they are addressed to, for the next start of the app. [wall] is the wall clock now: ages are
     * stored, because the mailbox clock starts again. Wake targets are kept, so a recipient that sleeps through the restart can still
     * be woken. Left out: receive leases, and the device's own notices, which describe the process that is ending.
     */
    @Synchronized fun snapshot(wall: Long): String {
        val now = clock()
        purge(now)
        val people = JSONArray()
        seats.values.filter { it.session != null }.forEach {
            people.put(JSONObject().put("id", it.id).put("owner", it.owner).put("session", it.session).put("name", it.name).put("age", now - it.seen)
                .putOpt("wake", it.wake?.toJson()))
        }
        // A pairing's own seat is made again from the registered pairings; only its wake target has to be carried over.
        val wakes = JSONObject()
        restoredWakes.forEach { (owner, wake) -> wakes.put(owner, wake.toJson()) }
        seats.values.filter { it.session == null }.forEach { wakes.putOpt(it.owner, it.wake?.toJson()) }
        val notes = JSONArray()
        entries.values.filter {
            it.note.tabSlot == null && (it.note.kind == null ||
                it.key.startsWith(WATCH_OUTSIDE) && it.note.kind in setOf("github","review_request"))
        }.forEach {
            notes.put(JSONObject().put("id", it.note.id).put("from", it.note.from).put("text", it.note.text).put("age", now - it.note.createdAt)
                .putOpt("fromId", it.note.fromId).putOpt("sender", it.sender).put("target", it.target).put("key", it.key)
                .putOpt("watchKind",if(it.key.startsWith(WATCH_OUTSIDE))it.note.kind else null)
                .put("delivered", it.delivered).put("fetched", it.fetched)
                .putOpt("receiverSession", it.receiverSession).putOpt("senderSession", it.senderSession))
        }
        return JSONObject().put("v", 1).put("wall", wall).put("seats", people).put("wakes", wakes).put("notes", notes).toString()
    }

    /** Loads [snapshot] into a mailbox that just started. Time the app was off counts toward the retention. Damaged text changes nothing. */
    @Synchronized fun restore(json: String, wall: Long): Boolean {
        val now = clock()
        val people = ArrayList<Seat>()
        val notes = ArrayList<Entry>()
        val wakes = HashMap<String, WakeTarget>()
        try {
            val root = JSONObject(json)
            if (root.getInt("v") != 1) return false
            val off = (wall - root.getLong("wall")).coerceAtLeast(0)
            fun at(o: JSONObject) = now - o.getLong("age").coerceAtLeast(0) - off
            fun text(o: JSONObject, key: String) = if (o.has(key)) o.getString(key) else null
            val s = root.getJSONArray("seats")
            for (i in 0 until s.length()) s.getJSONObject(i).let {
                people.add(Seat(it.getString("id"), it.getString("owner"), it.getString("session"), it.getString("name"), at(it),
                    wake = WakeTarget.fromJson(it.optJSONObject("wake"))))
            }
            val w = root.optJSONObject("wakes") ?: JSONObject()
            for (owner in w.keys()) wakes[owner] = WakeTarget.fromJson(w.optJSONObject(owner)) ?: continue
            val n = root.getJSONArray("notes")
            for (i in 0 until n.length()) n.getJSONObject(i).let {
                val key=it.getString("key")
                val kind=text(it,"watchKind")
                if(key.startsWith(WATCH_OUTSIDE) && kind !in setOf("github","review_request"))return false
                if(!key.startsWith(WATCH_OUTSIDE) && kind!=null)return false
                notes.add(Entry(text(it, "sender"), it.getString("target"),
                    Note(it.getString("id"), it.getString("from"), it.getString("text").take(MAX_TEXT), at(it), kind=kind,fromId = text(it, "fromId")),
                    key, it.getBoolean("delivered"), it.getBoolean("fetched"), text(it, "receiverSession"), text(it, "senderSession")))
            }
        } catch (_: org.json.JSONException) { return false }
        for (seat in people) if (seats.values.none { it.id == seat.id }) seats.putIfAbsent(seatKey(seat.owner, seat.session), seat)
        for ((owner, wake) in wakes) {
            val seat = seats[owner]
            if (seat == null) restoredWakes[owner] = wake else if (seat.wake == null) seat.wake = wake
        }
        for (entry in notes.takeLast(256)) entries.putIfAbsent(entry.note.id, entry)
        purge(now)
        wake()
        return true
    }

    private fun wake() = synchronized(arrivals) { arrivals.notifyAll() }


    private fun purge(now: Long) {
        entries.values.removeAll { e -> (now - e.note.createdAt >= RETAIN_MS).also { if (it) expired[e.note.id] = e.sender } }
        while (expired.size > 256) expired.remove(expired.keys.first())
        // Subscription seats are bounded: drop stale ones, then the least recently seen beyond the cap.
        // A quiet seat goes before one that can still be reached or is still owed an answer: polling now, holding a
        // wake target, with an undelivered message waiting, or the sender of a message still retained (its fromId).
        seats.values.filter { it.session != null && now - it.seen >= RETAIN_MS }.forEach { retire(it) }
        val subs = seats.values.filter { it.session != null }
        if (subs.size > MAX_SUBSCRIBERS) {
            val senders = senders()
            val waiting = waitingSeats()
            fun owed(seat: Seat) = seat.receiveUntil > now || seat.wake != null || seat.id in senders ||
                seatKey(seat.owner, seat.session) in waiting
            subs.sortedWith(compareBy({ owed(it) }, { it.seen })).take(subs.size - MAX_SUBSCRIBERS)
                .forEach { stale -> retire(stale) }
        }
        while (retired.size > 256) retired.remove(retired.first())
    }

    /** Ids of seats that sent a message still retained here: an answer to that message's fromId has to resolve. */
    private fun senders(): Set<String> {
        val out = HashSet<String>()
        for (e in entries.values) e.note.fromId?.let { out.add(it) }
        return out
    }

    /** Keys (owner and session) of seats that have an undelivered message waiting for them. */
    private fun waitingSeats(): Set<String> {
        val out = HashSet<String>()
        for (e in entries.values) if (!e.delivered) e.receiverSession?.let { out.add(seatKey(e.target, it)) }
        return out
    }

    /** Removes [seat] and remembers its id, so a later send to it answers expired instead of unknown. */
    private fun retire(seat: Seat) {
        seats.values.remove(seat)
        retired.add(seat.id)
    }
    private fun state(e: Entry) = Result(if (e.delivered) "delivered" else "queued", e.note.id, e.fetched)

    companion object {
        const val MAX_TEXT = 1000
        const val REQUEST_ID = "^[A-Za-z0-9_-]{1,64}$"
        /** The limit counts characters (code points), as the schema's maxLength does. */
        fun fits(text: String) = text.codePointCount(0, text.length) <= MAX_TEXT
        private const val OUTSIDE = "outside:"
        private const val WATCH_OUTSIDE = "watch-outside:"
        const val JOIN_MS = 60_000L
        const val MAX_OUTSIDE = 20
        const val EVENT = "notification_arrived"
        const val MAX_EVENTS = 100
        const val MAX_ENTRIES = 256
        private const val MAX_PARTS = 16
        private const val PART_HEAD = 8
        private const val CUT_ROOM = 64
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
