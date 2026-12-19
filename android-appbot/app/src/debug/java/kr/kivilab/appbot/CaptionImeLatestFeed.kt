package kr.kivilab.appbot

import java.util.Collections

/** Unwired process-local mailbox. The sender has already applied private archive/IME eligibility policy. */
internal class CaptionImeLatestFeed(
    /** Must enqueue onto the same main looper as lifecycle and rendering, never run inline. */
    private val enqueueMain: (() -> Unit) -> Unit,
    private val isMain: () -> Boolean,
) {
    class Source internal constructor()

    class Row(val sessionId: Long, val sequence: Long, val approvedRevision: Long?, val label: String) {
        override fun toString() = "Row(label=<redacted>)"
    }

    class Batch(val revision: Long, val durableCommitNs: Long, rows: List<Row>) {
        val newestFirst: List<Row> = Collections.unmodifiableList(rows.toList())
        override fun toString() = "Batch(revision=$revision, count=${newestFirst.size})"
    }

    /** Compare the real connection plus generation; package/field alone is insufficient. */
    class EditorLease(val generation: Long, val connection: Any)
    class Subscriber internal constructor()

    interface Receiver {
        /** Samples a visible, unlocked, verified normal editor AND ready private display boundary. */
        fun currentEditor(): EditorLease?
        /** Read-only presentation. Never commits editor input. */
        fun present(batch: Batch?)
    }

    private class Subscription(val token: Subscriber, val attached: EditorLease, val receiver: Receiver)
    private class Pending(val source: Source, val batch: Batch)

    private val mutex = Any()
    private var source: Source? = null   // mutex
    private var pending: Pending? = null // mutex
    private var highest = 0L            // mutex
    private var posted = false          // mutex
    private var latest: Batch? = null   // main only
    private var visible: Subscription? = null // main only

    fun openSource(): Source {
        mainOnly()
        return Source().also { x ->
            synchronized(mutex) {
                source = x
                pending = null
                highest = 0
            }
            latest = null
            render()
        }
    }

    fun closeSource(token: Source): Boolean {
        mainOnly()
        synchronized(mutex) {
            if (source !== token) return false
            source = null
            pending = null
        }
        latest = null
        render()
        return true
    }

    /** Durable commit sequence, never wall-clock sort. Worker publications coalesce before the next UI turn. */
    fun offer(token: Source, batch: Batch): Boolean {
        if (!valid(batch)) return false
        val mustPost = synchronized(mutex) {
            if (source !== token || batch.revision <= highest) return false
            highest = batch.revision
            pending = Pending(token, batch)
            (!posted).also { posted = true }
        }
        if (mustPost) enqueueMain(::drain)
        return true
    }

    fun attach(editor: EditorLease, receiver: Receiver): Subscriber {
        mainOnly()
        require(editor.generation > 0)
        visible?.receiver?.present(null)
        return Subscriber().also {
            visible = Subscription(it, editor, receiver)
            render()
        }
    }

    fun detach(token: Subscriber): Boolean {
        mainOnly()
        val current = visible?.takeIf { it.token === token } ?: return false
        visible = null
        current.receiver.present(null)
        return true
    }

    /** Call on keyboard window/input lifecycle, editor transition, loss of local privacy or lock. */
    fun editorChanged() {
        mainOnly()
        render()
    }

    private fun drain() {
        mainOnly()
        val next = synchronized(mutex) {
            posted = false
            pending.also { pending = null }?.takeIf { it.source === source }
        }
        if (next != null) {
            latest = next.batch
            render()
        }
    }

    private fun render() {
        val current = visible ?: return
        val actual = current.receiver.currentEditor()
        if (actual == null || actual.generation != current.attached.generation ||
            actual.connection !== current.attached.connection
        ) {
            visible = null
            current.receiver.present(null)
            return
        }
        current.receiver.present(latest)
    }

    private fun valid(b: Batch): Boolean {
        if (b.revision <= 0 || b.durableCommitNs <= 0 || b.newestFirst.size > 9) return false
        val identities = HashSet<Pair<Long, Long>>()
        return b.newestFirst.all { r ->
            r.sessionId > 0 && r.sequence >= 0 && (r.approvedRevision == null || r.approvedRevision > 0) &&
                r.label.isNotBlank() && r.label.length <= 1024 && identities.add(r.sessionId to r.sequence)
        }
    }

    private fun mainOnly() = check(isMain()) { "caption presentation and revocation must run on main" }
}
