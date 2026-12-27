package kr.kivilab.appbot.ui

/**
 * Which anonymous speaker number belongs to a saved sentence, so the line keeps "화자 N" after it is finished. Memory only: the
 * number is never written to the archive, and it is gone when the app process ends. A number belongs to one capture.
 */
internal class SavedSentenceSpeakers(private val bound: Int = 512) {
    private class Entry(var number: () -> Int?, var last: Int? = null)

    private val saved = LinkedHashMap<DeferredRecognitionQueue.Key, Entry>()

    /** [number] is asked again on every read: a voice may be recognized after its sentence was saved. */
    @Synchronized fun link(key: DeferredRecognitionQueue.Key, number: () -> Int?) {
        saved[key] = Entry(number, number())
        while (saved.size > bound) saved.remove(saved.keys.first())
    }

    /** The speaker's label, or null for a sentence whose voice is not known. */
    @Synchronized fun label(key: DeferredRecognitionQueue.Key): String? {
        val entry = saved[key] ?: return null
        entry.number()?.let { entry.last = it }
        return entry.last?.let { LiveSpeakerRows.label(it) }
    }

    /** The capture stops and forgets its voices: keep the numbers found so far and let go of the capture. */
    @Synchronized fun settle() = saved.values.forEach { entry ->
        entry.number()?.let { entry.last = it }
        entry.number = { null }
    }

    companion object {
        val current = SavedSentenceSpeakers()
    }
}
