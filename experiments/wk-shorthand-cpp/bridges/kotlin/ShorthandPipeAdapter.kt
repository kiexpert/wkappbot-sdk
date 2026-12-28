package kr.kivilab.appbot.ui

import kotlin.math.roundToInt

/**
 * WK Shorthand NDJSON pipe (schema v1) -> AppBot live-row rendering contract.
 *
 * Pure Kotlin/JVM: the adapter depends only on the AppBot live-row contract
 * types in this package ([DictationLiveRows], [LocalCaptionPreview],
 * [DictationLiveProgress]) and on the standard library. It never touches
 * Android, PCM, files, the archive or the IME.
 *
 * One pipe row carries eight scalar keys:
 *   seq, ts_ms, source, kind, track_id, echo_suppressed, tempo_delta, status
 *
 * Mapping onto the existing contract (no new UI type is invented):
 *   source           -> DictationLiveRows.Row.streamId (genuine producer id)
 *   track_id         -> DictationLiveRows.Row.trackId (provider-owned transient id)
 *   status "active"  -> Row.sourceState = ACTIVE, Row.finished = false
 *   status "ended"   -> Row.sourceState = ENDED,  Row.finished = true
 *                       (DictationLiveRows.project then retires the row)
 *   status "ignored" -> no row change: a rejected ghost candidate or an echo
 *                       never opens, moves or steals a row
 *   ts_ms            -> Row.startSeconds = ts_ms / 1000f,
 *                       DictationLiveProgress tenths = ts_ms / 100
 *                       (DictationLiveProgress.collecting(frames = ts_ms / 20))
 *   kind "syllable"  -> one live row update with an honest acoustic progress
 *                       marker (no text: live words stay the recognizer's)
 *   kind "tempo_hint"-> refreshes the row's estimatedSyllableFrames from the
 *                       delta-tempo hint (5..23 frames, the contract's display
 *                       range for DictationChatPresentation.rhythmLabel)
 *   echo_suppressed  -> must be true only for kind "echo_suppressed"
 *   tempo_delta      -> signed relative tempo estimate (+, faster); 0 unless
 *                       kind is "tempo_hint"
 *
 * Stale or duplicate rows (seq <= last accepted seq) are dropped, so a late
 * or replayed line can never overwrite a newer row. Malformed lines are
 * dropped and counted; one bad line never breaks the stream.
 */
internal class ShorthandPipeAdapter {

    enum class Kind(val wire: String) {
        SYLLABLE("syllable"),
        REJECTED("rejected"),
        ECHO_SUPPRESSED("echo_suppressed"),
        TEMPO_HINT("tempo_hint"),
    }

    enum class Status(val wire: String) {
        ACTIVE("active"),
        IGNORED("ignored"),
        ENDED("ended"),
    }

    /** One validated NDJSON pipe row. */
    data class Row(
        val seq: Long,
        val tsMs: Long,
        val source: String,
        val kind: Kind,
        val trackId: String?,
        val echoSuppressed: Boolean,
        val tempoDelta: Double,
        val status: Status,
    )

    private val live = LinkedHashMap<String, DictationLiveRows.Row>()
    private val lastSyllableTs = HashMap<String, Long>()
    private val lastIntervalFrames = HashMap<String, Int>()

    /** Per-source last accepted sequence number; rows with seq <= it are stale. */
    private val lastSeqBySource = HashMap<String, Long>()
    /** Rows that updated the live presentation (syllable, tempo hint, ended). */
    var applied: Int = 0
        private set
    /** Valid rows that intentionally changed nothing (rejected, echo, no-op hint). */
    var ignored: Int = 0
        private set
    /** Malformed or stale rows. */
    var dropped: Int = 0
        private set

    /** Last accepted sequence number of one producer source (-1 before the first row). */
    fun lastSeqOf(source: String): Long = lastSeqBySource[source] ?: -1L

    /** Live rows keyed by the contract key (one per genuine source). */
    fun rows(): List<DictationLiveRows.Row> = live.values.toList()

    /** The provider seam: an immutable snapshot the home feed can read. */
    fun snapshot(): DictationLiveRows.Snapshot = DictationLiveRows.Snapshot(rows(), progress = null)

    /** Parses one line and applies it. Returns the updated row, or null when the line changed nothing. */
    fun accept(line: String): DictationLiveRows.Row? {
        val row = parse(line)
        if (row == null) {
            dropped++
            return null
        }
        return accept(row)
    }

    /** Applies one already parsed row. Returns the updated row, or null when nothing changed. */
    fun accept(row: Row): DictationLiveRows.Row? {
        val last = lastSeqBySource[row.source] ?: -1L
        if (row.seq <= last) {
            dropped++
            return null
        }
        lastSeqBySource[row.source] = row.seq
        return when (row.kind) {
            Kind.SYLLABLE -> if (row.status == Status.ENDED) endRow(row) else activeRow(row)
            Kind.REJECTED, Kind.ECHO_SUPPRESSED -> {
                ignored++
                null
            }
            Kind.TEMPO_HINT -> tempoHint(row)
        }
    }

    fun reset() {
        live.clear()
        lastSyllableTs.clear()
        lastIntervalFrames.clear()
        lastSeqBySource.clear()
        applied = 0
        ignored = 0
        dropped = 0
    }

    private fun activeRow(row: Row): DictationLiveRows.Row {
        val prev = lastSyllableTs[row.source]
        var estimate: Int? = null
        if (prev != null) {
            val intervalMs = row.tsMs - prev
            if (intervalMs > 0) {
                val frames = (intervalMs / FRAME_MS.toDouble()).roundToInt()
                lastIntervalFrames[row.source] = frames
                if (frames in RHYTHM_MIN_FRAMES..RHYTHM_MAX_FRAMES) estimate = frames
            }
        }
        lastSyllableTs[row.source] = row.tsMs
        val frames = (row.tsMs / FRAME_MS).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val line = DictationLiveRows.Row(
            streamId = row.source,
            view = EMPTY_VIEW,
            progress = DictationLiveProgress.collecting(frames = frames, rhythm = estimate),
            sourceState = DictationLiveRows.SourceState.ACTIVE,
            trackId = row.trackId,
        )
        live[line.key] = line
        applied++
        return line
    }

    private fun endRow(row: Row): DictationLiveRows.Row {
        val ended = DictationLiveRows.Row(
            streamId = row.source,
            view = EMPTY_VIEW,
            progress = null,
            sourceState = DictationLiveRows.SourceState.ENDED,
            trackId = row.trackId,
            finished = true,
        )
        // The contract's own projection retires the key: ENDED with the matching
        // track id removes the row instead of inventing a replacement rule.
        val projected = DictationLiveRows.project(live.values.toList() + ended)
        live.clear()
        projected.forEach { live[it.key] = it }
        lastSyllableTs.remove(row.source)
        lastIntervalFrames.remove(row.source)
        applied++
        return ended
    }

    private fun tempoHint(row: Row): DictationLiveRows.Row? {
        val cur = live[keyOf(row.source)]
        val base = lastIntervalFrames[row.source]
        val progress = cur?.progress
        if (cur == null || base == null || progress == null) {
            ignored++
            return null
        }
        val ratio = 1.0 + row.tempoDelta
        if (!(ratio > 0.0)) {
            ignored++
            return null
        }
        // The hint reports older/recent tempo: recent period ~= base / ratio.
        // The next accepted syllable replaces this with its measured interval.
        val frames = (base / ratio).roundToInt()
        val estimate = frames.takeIf { it in RHYTHM_MIN_FRAMES..RHYTHM_MAX_FRAMES }
        if (progress.estimatedSyllableFrames == estimate) {
            ignored++
            return null
        }
        val updated = cur.copy(progress = progress.copy(estimatedSyllableFrames = estimate))
        live[updated.key] = updated
        applied++
        return updated
    }

    companion object {
        const val SCHEMA_VERSION = 1
        /** 10 ms hops per 20 ms frame used by DictationLiveProgress / estimatedSyllableFrames. */
        const val FRAME_MS = 20L
        /** The rhythm display range of DictationChatPresentation.rhythmLabel (5..23 frames = 100..460 ms). */
        const val RHYTHM_MIN_FRAMES = 5
        const val RHYTHM_MAX_FRAMES = 23

        private val EMPTY_VIEW = LocalCaptionPreview.View("", "")
        private val EXPECTED_KEYS = linkedSetOf("seq", "ts_ms", "source", "kind", "track_id",
            "echo_suppressed", "tempo_delta", "status")
        private val KIND = Kind.values().associateBy { it.wire }
        private val STATUS = Status.values().associateBy { it.wire }

        // Producer stream id: bounded, lowercase, printable; never a speaker label.
        private val SOURCE = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
        // Provider-owned transient track id: printable token, no control characters.
        private val TRACK = Regex("^[A-Za-z0-9:._-]{1,64}$")

        fun keyOf(source: String): String = "live:source:$source"

        /** Parses and validates one NDJSON line. Returns null for anything outside the contract. */
        fun parse(line: String): Row? {
            val obj = parseFlatObject(line) ?: return null
            if (obj.keys != EXPECTED_KEYS) return null
            val seq = (obj["seq"] as? String)?.toLongOrNull() ?: return null
            val tsMs = (obj["ts_ms"] as? String)?.toLongOrNull() ?: return null
            val source = obj["source"] as? String ?: return null
            val kind = KIND[obj["kind"] as? String ?: return null] ?: return null
            val trackRaw = obj["track_id"]
            val trackId = when (trackRaw) {
                null -> null
                is String -> trackRaw
                else -> return null
            }
            val echo = obj["echo_suppressed"] as? Boolean ?: return null
            val tempoDelta = (obj["tempo_delta"] as? String)?.toDoubleOrNull() ?: return null
            val status = STATUS[obj["status"] as? String ?: return null] ?: return null

            if (seq < 0 || tsMs < 0) return null
            if (!SOURCE.matches(source)) return null
            if (trackId != null && !TRACK.matches(trackId)) return null
            if (!tempoDelta.isFinite()) return null
            if (echo != (kind == Kind.ECHO_SUPPRESSED)) return null
            when (kind) {
                Kind.SYLLABLE -> if (status == Status.IGNORED || trackId == null || tempoDelta != 0.0) return null
                Kind.REJECTED -> if (status != Status.IGNORED || trackId == null || tempoDelta != 0.0) return null
                Kind.ECHO_SUPPRESSED -> if (status != Status.IGNORED || tempoDelta != 0.0) return null
                Kind.TEMPO_HINT -> if (status != Status.ACTIVE || trackId != null || tempoDelta == 0.0) return null
            }
            return Row(seq, tsMs, source, kind, trackId, echo, tempoDelta, status)
        }

        /**
         * Flat JSON object reader for the eight-key schema: strings, numbers
         * (kept as raw text), booleans and null. Nested values are rejected.
         */
        private fun parseFlatObject(line: String): Map<String, Any?>? {
            val s = line.trim()
            if (s.length < 2 || s.first() != '{' || s.last() != '}') return null
            val out = LinkedHashMap<String, Any?>()
            val end = s.length - 1
            var i = 1
            while (i < end) {
                while (i < end && s[i].isWhitespace()) i++
                if (i >= end) break
                if (s[i] == ',') { i++; continue }
                if (s[i] != '"') return null
                val kend = s.indexOf('"', i + 1)
                if (kend < 0 || kend >= end) return null
                val key = s.substring(i + 1, kend)
                if (out.containsKey(key)) return null
                i = kend + 1
                while (i < end && s[i].isWhitespace()) i++
                if (i >= end || s[i] != ':') return null
                i++
                while (i < end && s[i].isWhitespace()) i++
                if (i >= end) return null
                when (s[i]) {
                    '"' -> {
                        val sb = StringBuilder()
                        i++
                        var closed = false
                        while (i < end) {
                            val c = s[i]
                            if (c == '\\') {
                                if (i + 1 >= end) return null
                                sb.append(when (s[i + 1]) {
                                    '"' -> '"'; '\\' -> '\\'; '/' -> '/'; 'b' -> '\b'
                                    'f' -> '\u000c'; 'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'
                                    else -> return null
                                })
                                i += 2
                            } else if (c == '"') {
                                closed = true
                                i++
                                break
                            } else {
                                sb.append(c)
                                i++
                            }
                        }
                        if (!closed) return null
                        out[key] = sb.toString()
                    }
                    't', 'f', 'n' -> {
                        val start = i
                        while (i < end && s[i] != ',' && !s[i].isWhitespace()) i++
                        when (s.substring(start, i)) {
                            "true" -> out[key] = true
                            "false" -> out[key] = false
                            "null" -> out[key] = null
                            else -> return null
                        }
                    }
                    else -> {
                        val start = i
                        while (i < end && s[i] != ',' && s[i] != '}' && !s[i].isWhitespace()) i++
                        val tok = s.substring(start, i)
                        if (tok.isEmpty()) return null
                        if (tok.any { it == '{' || it == '[' || it == '"' }) return null
                        out[key] = tok
                    }
                }
            }
            return out
        }
    }
}
