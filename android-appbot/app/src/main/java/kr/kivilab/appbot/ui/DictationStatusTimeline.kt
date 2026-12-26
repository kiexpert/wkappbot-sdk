package kr.kivilab.appbot.ui

/** Volatile presentation history, not a transcript or IME source. Events
 * follow sentence timestamps; a latched loss does not create repeated rows. */
internal class DictationStatusEvents(private val now: () -> Long = System::currentTimeMillis) {
    enum class Kind { OTHER, PHASE, BACKLOG, WEAK }
    data class Event(val id: Long, val at: Long, val text: String, val error: Boolean = false,
        val kind: Kind = Kind.OTHER)
    private val events = ArrayDeque<Event>()
    private var sequence = 0L
    private var backlog = DictationBacklogMonitor.Level.KEEPING_UP
    private var phase = "OFF"
    private var weakCount = 0
    private var weakEventId: Long? = null
    private var lastLoss: Event? = null

    @Synchronized fun backlog(level: DictationBacklogMonitor.Level) {
        if (backlog == level) return
        backlog = level
        when (level) {
            DictationBacklogMonitor.Level.LOST -> add("일부 음성이 빠졌어요.", true, Kind.BACKLOG)
            // Routine pressure is current UI state, not another transcript/history row.
            DictationBacklogMonitor.Level.BEHIND, DictationBacklogMonitor.Level.KEEPING_UP -> Unit
        }
    }

    @Synchronized fun phase(next: String) {
        if (phase == next) return
        phase = next
        when (next) {
            "ACTIVE" -> add("받아쓰는 중 · 자동 음향 분석", kind = Kind.PHASE)
            "STARTING" -> add("마이크와 모델 준비 중", kind = Kind.PHASE)
            "STOPPING" -> add("받아쓰기 중지 중", kind = Kind.PHASE)
            "OFF" -> add("받아쓰기 종료", kind = Kind.PHASE)
        }
    }

    @Synchronized fun weakCandidates(count: Int) {
        if (count == weakCount) return
        if (count <= 0) {
            weakEventId = null
        } else {
            val index = events.indexOfFirst { it.id == weakEventId }
            val text = "약한 음향 단서 ${count}회"
            if (index >= 0) events[index] = events[index].copy(text = text)
            else if (weakCount <= 0 || weakEventId == null) { add(text, kind = Kind.WEAK); weakEventId = sequence }
        }
        weakCount = count
    }

    @Synchronized fun snapshot(): List<Event> = events.toList().let { rows ->
        // A cache eviction must not erase the latest known loss. It stays at its
        // original timestamp, not pinned as a new warning at the tail.
        val loss = lastLoss
        if (loss != null && rows.none { it.id == loss.id }) listOf(loss) + rows else rows
    }
    private fun add(text: String, error: Boolean = false, kind: Kind = Kind.OTHER) {
        val event = Event(++sequence, now(), text, error, kind)
        events.addLast(event)
        if (error) lastLoss = event
        // Volatile UI cache only; bounded independently from the durable archive.
        if (events.size > 64) events.removeFirst()
    }
}

/** Human-readable instantaneous queue state. Never implies per-utterance correction. */
internal object DictationQueuePresentation {
    fun label(level: DictationBacklogMonitor.Level, active: Boolean): String? = when (level) {
        DictationBacklogMonitor.Level.LOST -> "처리 상태: 일부 입력 누락"
        DictationBacklogMonitor.Level.BEHIND -> if (active) "처리 상태: 순차 처리 중" else null
        DictationBacklogMonitor.Level.KEEPING_UP -> if (active) "처리 상태: 정상 범위" else null
    }
}

internal object DictationStatusTimeline {
    val events = DictationStatusEvents()
}
