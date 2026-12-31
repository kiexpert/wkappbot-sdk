package kr.kivilab.appbot

/** Bounded unconfirmed requests only; approved watches and pairing identities never expire here. */
internal class GitHubWatchDraftQueue(private val now: () -> Long, private val newId: () -> String = { java.util.UUID.randomUUID().toString() }) {
    data class Draft(val id: String, val pairing: AiPairing, val scope: GitHubWatchRegistry.Scope,
                     val spec: GitHubWatchRegistry.Spec, val revokeId: String? = null)
    data class Proposal(val draft: Draft? = null, val reason: String = "owner_confirmation_required")
    private data class Entry(val draft: Draft, val created: Long)
    private val pending = LinkedHashMap<String, Entry>()
    private fun prune() { val t = now(); pending.entries.removeAll { t - it.value.created >= TTL_MS } }
    private fun append(p: AiPairing, s: GitHubWatchRegistry.Scope, f: GitHubWatchRegistry.Spec, revoke: String? = null): Draft? {
        val id = newId(); if (id in pending) return null
        return Draft(id,p,s,f,revoke).also { pending[id] = Entry(it,now()) }
    }
    @Synchronized fun propose(p: AiPairing, s: GitHubWatchRegistry.Scope, f: GitHubWatchRegistry.Spec): Proposal {
        prune(); if (p.id != s.pairingId) return Proposal(reason = "owner_scope_required")
        val adds = pending.values.map { it.draft }.filter { it.revokeId == null }
        adds.firstOrNull { it.scope == s && it.spec == f }?.let { return Proposal(it) }
        if (adds.count { it.pairing.id == p.id } >= MAX_PER_PAIR) return Proposal(reason = "pending_pairing_limit")
        if (adds.size >= MAX_ADDS) return Proposal(reason = "pending_limit")
        return append(p,s,f)?.let { Proposal(it) } ?: Proposal(reason = "id_unavailable")
    }
    @Synchronized fun revoke(p: AiPairing, w: GitHubWatchRegistry.Watch, currentIds: Set<String>): String? {
        prune(); if (w.id !in currentIds || p.id != w.scope.pairingId) return null
        pending.entries.removeAll { it.value.draft.revokeId?.let { rid -> rid !in currentIds } == true }
        pending.values.firstOrNull { it.draft.revokeId == w.id }?.let { return it.draft.id }
        if (pending.values.count { it.draft.revokeId != null } >= GitHubWatchRegistry.MAX_WATCHES) return null
        return append(p,w.scope,w.spec,w.id)?.id
    }
    @Synchronized fun list(): List<Draft> { prune(); return pending.values.map { it.draft } }
    @Synchronized fun get(id: String): Draft? { prune(); return pending[id]?.draft }
    @Synchronized fun take(id: String): Draft? { prune(); return pending.remove(id)?.draft }
    @Synchronized fun deny(id: String) { pending.remove(id) }
    companion object { const val MAX_PER_PAIR=2; const val MAX_ADDS=16; const val TTL_MS=10*60_000L }
}
