package kr.kivilab.appbot

import java.security.SecureRandom

/**
 * One owner consent per OAuth connection, answered on the PHONE (replaces typing a pairing code into the web page).
 * /authorize is reachable over the public tunnel, so the web page can never approve by itself: it only creates a pending
 * request and polls. At most one request is pending at a time and each lives [TTL_MS]; the phone shows the client name,
 * the redirect host and what the client gets, with one Allow button; allowing also takes the phone's screen lock.
 */
class OAuthApproval(private val clock: () -> Long = System::currentTimeMillis) {
    enum class State { PENDING, APPROVED, DENIED, EXPIRED, UNKNOWN }

    class Pending(val id: String, val params: Map<String, String>, val clientName: String, val redirectHost: String,
                  val expiresAt: Long, @Volatile var state: State = State.PENDING, @Volatile var consumed: Boolean = false)

    private val random = SecureRandom()
    private var current: Pending? = null
    /** Owner decisions shown to the owner as taps: the count a QA run asserts on (must be 1 per connection). */
    @Volatile var consentEvents = 0; private set

    @Synchronized fun request(params: Map<String, String>, clientName: String, redirectHost: String): Pending? {
        val now = clock()
        val c = current
        if (c != null && now < c.expiresAt && c.state == State.PENDING) {
            // the same request refreshed by the browser keeps its card; a different one is refused while a card is open
            return if (c.params == params) c else null
        }
        val id = ByteArray(16).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        return Pending(id, params, clientName.ifBlank { "AI" }.take(40), redirectHost, now + TTL_MS).also { current = it }
    }

    /** The pairing-code road approved this connection another way: drop the open card. */
    @Synchronized fun cancelPending() { current = null }

    @Synchronized fun pending(): Pending? = current?.takeIf { clock() < it.expiresAt && it.state == State.PENDING }

    /** [unlocked]: the owner has just confirmed the phone's screen lock. Without it an allow changes nothing. */
    @Synchronized fun decide(id: String, allow: Boolean, unlocked: Boolean): Boolean {
        if (allow && !unlocked) return false
        val c = current?.takeIf { it.id == id && clock() < it.expiresAt && it.state == State.PENDING } ?: return false
        c.state = if (allow) State.APPROVED else State.DENIED
        consentEvents++
        return true
    }

    @Synchronized fun state(id: String): State {
        val c = current?.takeIf { it.id == id } ?: return State.UNKNOWN
        return if (c.state == State.PENDING && clock() >= c.expiresAt) State.EXPIRED else c.state
    }

    /** The approved request, once: a second poll cannot mint a second code. */
    @Synchronized fun consume(id: String): Pending? {
        val c = current?.takeIf { it.id == id && it.state == State.APPROVED && !it.consumed } ?: return null
        c.consumed = true
        return c
    }

    companion object { const val TTL_MS = 120_000L }
}
