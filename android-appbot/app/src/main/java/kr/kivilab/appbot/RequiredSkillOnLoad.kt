package kr.kivilab.appbot

/**
 * Strict on-load bookkeeping, independent of transport and the action/intent policy.
 *
 * The eventual adapter must derive [VerifiedSession] from authenticated, server-verified
 * ownership and session state, not request fields or asserted headers. Only the handler that
 * served the full required content may finish a [ReadTicket]; no completion MCP tool or
 * external receipt endpoint is implied. This proves delivery of a successful full read,
 * not that a human or model understood the content.
 *
 * This module is deliberately not attached to any transport yet.
 */
internal class RequiredSkillOnLoad(private val maxTrackedSessions: Int = 1024) {
    init { require(maxTrackedSessions > 0) }

    class Manifest private constructor(val version: String, val required: List<String>) {
        companion object {
            private val versionId = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}")
            private val skillId = Regex("[a-z0-9][a-z0-9._/-]{0,127}")

            /** Invalid and empty configs cannot silently become a completed on-load. */
            fun fromConfig(version: String, required: List<String>): Manifest? {
                if (!versionId.matches(version) || required.size !in 1..128 ||
                    required.any { id -> !skillId.matches(id) || id.split('/').any { it == "." || it == ".." || it.isEmpty() } } ||
                    required.toSet().size != required.size
                ) return null
                return Manifest(version, java.util.Collections.unmodifiableList(required.sorted()))
            }
        }
    }

    data class VerifiedSession(val ownerKey: String, val serverSessionKey: String) {
        init { require(ownerKey.isNotBlank() && serverSessionKey.isNotBlank()) }
    }

    sealed interface Call {
        data object Protocol : Call
        data object SkillSearch : Call
        data class FullSkillRead(val id: String) : Call
        data object Ordinary : Call
    }

    sealed interface Decision {
        data object Allow : Decision
        data class BootstrapRead(val ticket: ReadTicket) : Decision
        data class Block(val reason: Reason, val missing: List<String> = emptyList()) : Decision
    }

    enum class Reason { CONFIG_REQUIRED, VERIFIED_SESSION_REQUIRED, REQUIRED_SKILLS_NOT_READ }
    enum class ReadOutcome { FULL_SUCCESS, PARTIAL_SUCCESS, FAILURE }

    class ReadTicket internal constructor(
        internal val session: VerifiedSession,
        internal val generation: Any,
        internal val skill: String,
    ) {
        private val consumed = java.util.concurrent.atomic.AtomicBoolean(false)
        internal fun finalizeOnce(): Boolean = consumed.compareAndSet(false, true)
    }

    private class Progress {
        val generation = Any()
        val completed = hashSetOf<String>()
    }

    private var manifest: Manifest? = null
    private val sessions = LinkedHashMap<VerifiedSession, Progress>(16, 0.75f, true)

    /** Set only by the trusted configuration source, not by tool arguments. */
    @Synchronized
    fun installManifest(next: Manifest?) {
        val old = manifest
        if (old?.version != next?.version || old?.required != next?.required) sessions.clear()
        manifest = next
    }

    @Synchronized
    fun closeSession(session: VerifiedSession) { sessions.remove(session) }

    @Synchronized
    fun admit(session: VerifiedSession?, call: Call): Decision {
        if (call == Call.Protocol) return Decision.Allow
        if (session == null) return Decision.Block(Reason.VERIFIED_SESSION_REQUIRED)
        val active = manifest ?: return Decision.Block(Reason.CONFIG_REQUIRED)
        val progress = sessions[session]
        val missing = active.required.filterNot { progress?.completed?.contains(it) == true }
        if (missing.isEmpty() || call == Call.SkillSearch) return Decision.Allow
        if (call is Call.FullSkillRead && call.id in active.required) {
            val state = progress ?: createProgress(session)
            return Decision.BootstrapRead(ReadTicket(session, state.generation, call.id))
        }
        return Decision.Block(Reason.REQUIRED_SKILLS_NOT_READ, missing)
    }

    /** Records only the exact full response associated with a previously admitted bootstrap read. */
    @Synchronized
    fun recordDelivery(ticket: ReadTicket, outcome: ReadOutcome) {
        val progress = sessions[ticket.session] ?: return
        if (progress.generation !== ticket.generation || manifest?.required?.contains(ticket.skill) != true) return
        if (ticket.finalizeOnce() && outcome == ReadOutcome.FULL_SUCCESS) progress.completed.add(ticket.skill)
    }

    private fun createProgress(session: VerifiedSession): Progress {
        if (sessions.size >= maxTrackedSessions) sessions.entries.iterator().run { next(); remove() }
        return Progress().also { sessions[session] = it }
    }
}
