package kr.kivilab.appbot

/** Only an aggregate leaves this in-memory tracker. Keys are derived from verified OAuth grants. */
internal class UnpairedToolPresence(private val elapsedMs: () -> Long) {
    data class Snapshot(val count: Int = 0, val latestAgeSeconds: Long? = null)

    private val lastUsed = LinkedHashMap<String, Long>()

    @Synchronized fun record(grantKey: String, paired: Boolean) {
        if (paired) lastUsed.remove(grantKey)
        else lastUsed[grantKey] = elapsedMs()
    }

    @Synchronized fun snapshot(): Snapshot = Snapshot(
        count = lastUsed.size,
        latestAgeSeconds = lastUsed.values.maxOrNull()?.let { (elapsedMs() - it).coerceAtLeast(0) / 1000L },
    )

    @Synchronized fun clear() = lastUsed.clear()
}
