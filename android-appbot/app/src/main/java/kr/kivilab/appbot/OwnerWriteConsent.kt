package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/** A named connection on the bridge: the one a refused owner write may ask the owner about. [tokenId] is the token's digest, never the token. */
data class OwnerAsk(val tokenId: String, val name: String)

/**
 * The owner's per-connection permission to write to GitHub, for a named token that arrives through the public gateway.
 * A grant exists only after the owner allowed the card on the phone; it is stored per token digest, and revoking or
 * rotating the token removes it. At most one card waits per token; a denial holds until that card would have expired.
 * No Android type, so every rule is covered by OwnerWriteConsentTest.
 */
class OwnerWriteConsent(private val store: Store, private val clock: () -> Long = System::currentTimeMillis) {
    interface Store {
        fun read(): String?
        fun write(json: String): Boolean
    }

    class Card(val id: String, val tokenId: String, val name: String, val expiresAt: Long) {
        @Volatile var denied = false
    }

    /** [raise] is true only when this call made the card, so the phone is notified once. */
    class Waiting(val card: Card, val raise: Boolean, private val now: Long) {
        fun answer(): JSONObject = JSONObject().put("ok", false)
            .put("error", if (card.denied) "owner_write_consent_denied" else "owner_write_consent_pending")
            .put("message", if (card.denied) "The owner denied GitHub writing for this connection on the phone. Do not retry; ask the owner first."
                else "A consent card is waiting on the phone. Ask the owner to tap Allow there and confirm with the screen lock, then repeat this call.")
            .put("expiresInSeconds", ((card.expiresAt - now) / 1000).coerceAtLeast(0))
    }

    private val random = SecureRandom()
    private val cards = HashMap<String, Card>() // keyed by token digest

    private fun grants(): Set<String> = runCatching {
        val a = JSONArray(store.read() ?: "[]")
        (0 until a.length()).map { a.getString(it) }.toSet()
    }.getOrDefault(emptySet()) // unreadable means no grant

    private fun save(ids: Set<String>): Boolean = runCatching { store.write(JSONArray(ids.toList()).toString()) }.getOrDefault(false)

    @Synchronized fun allowed(tokenId: String): Boolean = tokenId in grants()

    @Synchronized fun ask(tokenId: String, name: String): Waiting {
        val now = clock()
        cards.values.removeAll { now >= it.expiresAt }
        cards[tokenId]?.let { return Waiting(it, false, now) }
        val id = ByteArray(16).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val card = Card(id, tokenId, name.take(40), now + TTL_MS)
        cards[tokenId] = card
        return Waiting(card, true, now)
    }

    /** The card [id] while it still waits for the owner. */
    @Synchronized fun card(id: String): Card? = cards.values.firstOrNull { it.id == id && !it.denied && clock() < it.expiresAt }

    /** The owner's answer; false when the card is gone or the grant could not be stored. */
    @Synchronized fun decide(id: String, allow: Boolean): Boolean {
        val c = card(id) ?: return false
        if (!allow) { c.denied = true; return true }
        if (!save(grants() + c.tokenId)) return false
        cards.remove(c.tokenId)
        return true
    }

    /** True while the owner's "no" to this connection still holds. */
    @Synchronized fun denied(tokenId: String): Boolean = cards[tokenId]?.let { it.denied && clock() < it.expiresAt } == true

    @Synchronized fun revoke(tokenId: String) {
        cards.remove(tokenId)
        if (tokenId in grants()) save(grants() - tokenId)
    }

    /** May this request write as the owner, and which named connection is it, if one? Every owner gate reads this one answer. */
    class Decision(val allowed: Boolean, val ask: OwnerAsk?)

    fun decision(release: Boolean, oauthAuthorized: Boolean, publicBase: String?, viaBridge: Boolean, named: OwnerAsk?): Decision {
        if (publicBase != GATEWAY) return Decision(false, null)
        // the owner's own phone sign-in (OAuth), as before; each gate still requires an owner release build
        if (oauthAuthorized) return Decision(true, null)
        // a named token needs the app's own bridge: the origin header alone can be typed by a loopback or tunnel client
        if (!release || !viaBridge || named == null) return Decision(false, null)
        return Decision(allowed(named.tokenId), named)
    }

    companion object {
        const val GATEWAY = "https://wkappbot-mcp.kiexpert.workers.dev"
        const val TTL_MS = 300_000L
    }
}
