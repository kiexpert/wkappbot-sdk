package kr.kivilab.appbot

import java.util.UUID

/**
 * One-time codes that arrive as phone notifications (an SMS-style text from a messaging app, a mail or login notice) are routed to the step that is
 * WAITING for them, never to anyone else: a flow registers (owner, service) first; only a notification from an allowlisted source package, naming that
 * service, carrying a 4-8 digit / XXXX-XXXX code, inside the flow's window, is consumed, and each code is used once. A code with no pending flow is
 * ignored. The code goes to the owner of the flow only; every log line carries it redacted. No READ_SMS / RECEIVE_SMS: the notification listener
 * already sees the text of the messaging app's notification.
 */
class PendingCodeFlows(private val clock: () -> Long = System::currentTimeMillis,
                       private val extraSources: Set<String> = emptySet()) {
    class Flow(val id: String, val owner: String, val service: String, val expiresAt: Long, internal val first: Boolean = false) {
        @Volatile var code: String? = null
        @Volatile var source: String? = null
        internal val lock = Object()
    }

    class Notice(val pkg: String, val title: String, val text: String)

    private val flows = LinkedHashMap<String, Flow>()
    private val used = HashSet<String>() // hash of every consumed (flow, code), so a re-posted notification cannot fire twice

    /** [first] is the sign-in page's own flow: it is offered a code before any other, whatever their age. */
    @Synchronized fun register(owner: String, service: String, ttlMs: Long = WINDOW_MS, first: Boolean = false): Flow? {
        val svc = service.lowercase().trim()
        if (svc !in SERVICES && svc != "test") return null
        purge()
        if (first) flows.values.removeAll { it.first } // one sign-in page waits at a time: the newest
        if (flows.values.count { it.owner == owner } >= 4) return null
        return Flow(UUID.randomUUID().toString().take(8), owner, svc, clock() + ttlMs.coerceIn(1_000, WINDOW_MS), first).also { flows[it.id] = it }
    }

    @Synchronized fun pending(): Int { purge(); return flows.size }

    @Synchronized fun cancel(flow: Flow) { flows.remove(flow.id) }

    /** Offers one notification. Returns the matched flow (its code is set and its waiter woken) or null when nothing was waiting for it. */
    @Synchronized fun offer(n: Notice): Flow? {
        purge()
        val code = extractCode(n.title + " " + n.text) ?: return null
        if (n.pkg !in SOURCES && n.pkg !in extraSources) return null
        val blob = (n.title + " " + n.text).lowercase()
        for (f in flows.values.sortedByDescending { it.first }) {
            if (f.code != null) continue
            val named = SERVICES[f.service]?.any { it in blob || it == n.pkg } ?: (f.service == "test")
            if (!named) continue
            val key = f.id + ":" + code
            if (!used.add(key)) continue
            f.code = code; f.source = n.pkg
            synchronized(f.lock) { f.lock.notifyAll() }
            return f
        }
        return null
    }

    /** Blocks until the flow's code arrives or [timeoutMs] passes; returns the code or null. Consumes the flow either way. */
    fun await(flow: Flow, timeoutMs: Long): String? {
        // Real elapsed time, not the injectable expiry clock: a waiter must always end.
        val deadline = System.nanoTime() + timeoutMs.coerceIn(0, WINDOW_MS) * 1_000_000L
        synchronized(flow.lock) {
            while (flow.code == null) {
                val left = (deadline - System.nanoTime()) / 1_000_000L
                if (left <= 0) break
                flow.lock.wait(minOf(left, 500))
            }
        }
        cancel(flow)
        return flow.code
    }

    private fun purge() { val now = clock(); flows.values.removeAll { now >= it.expiresAt } }

    companion object {
        const val WINDOW_MS = 120_000L
        /** Source packages whose notifications may carry a code: the messaging apps, mail, the services' own apps and AppBot itself. */
        val SOURCES = setOf("com.samsung.android.messaging", "com.google.android.apps.messaging", "com.google.android.gm", "com.github.android",
            "com.openai.chatgpt", "com.google.android.googlequicksearchbox", "com.google.android.gms", "kr.kivilab.appbot")
        /** service -> words or package names that must name it in the notification. */
        val SERVICES = mapOf(
            "github" to listOf("github", "com.github.android"),
            "google" to listOf("google", "g-", "com.google.android.gms"),
            "openai" to listOf("chatgpt", "openai", "com.openai.chatgpt"),
            "cloudflare" to listOf("cloudflare"),
            "appbot" to listOf("appbot", "kr.kivilab.appbot"),
        )
        private val DIGITS = Regex("(?<![0-9A-Za-z])([0-9]{4,8})(?![0-9A-Za-z])")
        private val GROUPED = Regex("(?<![0-9A-Za-z])([A-Z0-9]{4}-[A-Z0-9]{4})(?![0-9A-Za-z])")

        fun extractCode(text: String): String? = GROUPED.find(text)?.groupValues?.get(1) ?: DIGITS.find(text)?.groupValues?.get(1)

        /** The sources beyond [SOURCES]: only a debuggable build also accepts the shell package (so the emulator can post a test notification) and its own .debug package. A release build must never trust either: any app could be installed under those names. */
        fun extraSourcesFor(debuggable: Boolean): Set<String> = if (debuggable) setOf("com.android.shell", "kr.kivilab.appbot.debug") else emptySet()

        /** What may appear in a log or transcript. */
        fun redacted(code: String?) = if (code == null) "none" else "*".repeat(code.length)
    }
}
