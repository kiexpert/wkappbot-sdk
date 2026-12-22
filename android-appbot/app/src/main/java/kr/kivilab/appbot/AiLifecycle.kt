package kr.kivilab.appbot

import org.json.JSONArray

/**
 * Lifecycle notices for the AIs subscribed to the app (owner 2026-12-20): when AppBot stops gracefully (an in-place update, the user's exit) every
 * currently subscribed recipient gets one bounded notice, "AppBot stopping: <reason> <old version>"; only the PAIRING IDS of those recipients are kept
 * (never a message), and on the next start each still-valid pairing gets one "AppBot back online <version>, register again with ai_recv", then the list
 * is cleared. A crash or a force kill cannot notify from the phone: /health deviceOnline false stays the signal (see docs/guide/android-ai-notifications.md).
 * A notice is a normal mailbox entry, so it shows as delivered only once its recipient acknowledged it. Pure Kotlin, JVM-tested.
 */
internal class AiLifecycle(
    private val mailbox: AiMailbox,
    private val store: Store,
    private val version: String,
    /** Is this pairing id still a live pairing (revoked pairings are never notified). */
    private val validPairing: (String) -> Boolean,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    interface Store { fun read(): String?; fun write(json: String?) }

    @Volatile private var stopped = false

    /**
     * Graceful stop. Sends the stop notice to each listening seat, saves their pairing ids, and gives the recipients at most [waitMs] to fetch it
     * (best effort: it never holds an update longer than that). Returns how many recipients were notified. Idempotent within one process.
     */
    fun onStopping(reason: String, waitMs: Long = 1_500): Int {
        if (stopped) return 0
        stopped = true
        val seats = mailbox.listeningSeats()
        val ids = seats.map { it.first }.distinct().filter(validPairing)
        store.write(if (ids.isEmpty()) null else JSONArray(ids).toString())
        val text = "AppBot stopping: ${reason.take(40)} $version"
        var sent = 0
        for ((pairing, seat) in seats) if (pairing in ids && mailbox.notice(pairing, seat, KIND, text).ok) sent++
        var waited = 0L
        while (sent > 0 && mailbox.unfetched(KIND) > 0 && waited < waitMs) { sleep(50); waited += 50 }
        return sent
    }

    /** The stop did not happen (the owner cancelled the update): forget the saved pairings and allow a later stop to notify again. */
    fun onStopAborted() { stopped = false; store.write(null) }

    /** Start. Notifies the pairings saved by the last graceful stop that still exist, then forgets them. Returns how many pairings were notified. */
    fun onStarted(): Int {
        val saved = store.read()
        store.write(null)
        val ids = runCatching { JSONArray(saved ?: return 0).let { a -> (0 until a.length()).map { a.getString(it) } } }.getOrDefault(emptyList())
        var sent = 0
        for (id in ids.distinct().filter { AiPairing.validId(it) && validPairing(it) })
            if (mailbox.notice(id, null, KIND, "AppBot back online $version, register again with ai_recv").ok) sent++
        return sent
    }

    companion object { const val KIND = "lifecycle" }
}
