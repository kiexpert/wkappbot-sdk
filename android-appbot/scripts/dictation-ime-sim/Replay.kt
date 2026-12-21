import java.util.ArrayDeque

private class InputConnection {
    val committed = mutableListOf<String>()
    fun commitText(text: String, cursor: Int): Boolean {
        check(cursor == 1)
        committed += text
        return true
    }
}
private class EditorInfo(
    val packageName: String = "test.memo", val imeOptions: Int = 0, val inputType: Int = 1,
) {
    companion object { const val IME_FLAG_NO_PERSONALIZED_LEARNING = 0x1000000 }
}
private object InputType {
    const val TYPE_MASK_CLASS = 15
    const val TYPE_CLASS_TEXT = 1
    const val TYPE_MASK_VARIATION = 4080
    const val TYPE_TEXT_VARIATION_NORMAL = 0
    const val TYPE_TEXT_VARIATION_SHORT_MESSAGE = 64
    const val TYPE_TEXT_VARIATION_LONG_MESSAGE = 80
}
private object PrivateDictationArchive {
    data class Entry(val value: String) { fun displayedText() = value }
}
private class LinearLayout {
    val children = mutableListOf<Button>()
    fun removeAllViews() = children.clear()
    fun addView(button: Button) { children += button }
}
private class Button(@Suppress("UNUSED_PARAMETER") host: Replay) {
    var text: String = ""
    var maxLines: Int = 0
    var maxWidth: Int = 0
    var click: (() -> Unit)? = null
    fun setOnClickListener(action: () -> Unit) { click = action }
}
private class Ui {
    private val now = ArrayDeque<() -> Unit>()
    private val delayed = mutableSetOf<Runnable>()
    fun post(action: () -> Unit) { now.add(action) }
    fun removeCallbacks(r: Runnable) { delayed.remove(r) }
    fun postDelayed(r: Runnable, ms: Long) { check(ms == 1000L); delayed += r }
    fun flush() { while (now.isNotEmpty()) now.removeFirst().invoke() }
    fun tick() { val jobs = delayed.toList(); delayed.clear(); jobs.forEach { it.run() } }
}
private class Io {
    private val actions = ArrayDeque<() -> Unit>()
    fun execute(action: () -> Unit) { actions.add(action) }
    fun flush() { while (actions.isNotEmpty()) actions.removeFirst().invoke() }
}
private class Replay {
    val ui = Ui(); private val archiveIo = Io()
    var currentInputConnection: InputConnection? = InputConnection()
    var currentInputEditorInfo: EditorInfo? = EditorInfo()
    private var editorEpoch = 0L
    private var viewActive = false
    private var loading = false
    private var inserting = false
    private var strip: LinearLayout? = LinearLayout()
    private var rendered = emptyList<PrivateDictationArchive.Entry>()
    private val refresh = Runnable { loadStrip() }
    private val sentence = PrivateDictationArchive.Entry("다음 정류장은 City Hall입니다.")
    var reads = 0
    private fun latestCaptions(): List<PrivateDictationArchive.Entry> { reads++; return listOf(sentence) }
    private class Metrics(val density: Float = 1f)
    private class Resources(val displayMetrics: Metrics = Metrics())
    private val resources = Resources()
    fun start() { resetStrip(); viewActive = true; loadStrip() }
    fun stop() = resetStrip()
    fun finishWork() { archiveIo.flush(); ui.flush() }
    fun tick() { ui.tick(); finishWork() }
    fun button() = strip?.children?.singleOrNull()?.click
    // Production private methods inserted here by the runner. Android queues and editor are fakes.
    /* APPBOT_PRODUCTION_METHODS */
}
fun main() {
    val cases = linkedMapOf<String, () -> Unit>(
        "connection-null-then-ready" to {
            val r = Replay()
            r.currentInputConnection = null
            r.start(); r.finishWork(); check(r.button() == null)
            r.currentInputConnection = InputConnection()
            r.tick(); check(r.button() != null)
        },
        "connection-replaced-in-archive-read" to {
            val r = Replay(); r.start()
            r.currentInputConnection = InputConnection()
            r.finishWork(); check(r.button() == null)
            r.tick(); check(r.button() != null)
        },
        "detach-idles-and-drops-late-results" to {
            val r = Replay(); r.start(); r.stop(); r.finishWork()
            val reads = r.reads
            repeat(4) { r.tick() }
            check(r.button() == null && r.reads == reads)
        },
        "old-button-cannot-insert-into-new-connection" to {
            val r = Replay(); r.start(); r.finishWork()
            val prior = checkNotNull(r.button())
            val replacement = InputConnection()
            r.currentInputConnection = replacement
            prior(); r.finishWork(); r.tick()
            check(replacement.committed.isEmpty())
            checkNotNull(r.button())(); r.finishWork()
            check(replacement.committed.size == 1)
        },
        "no-replay-of-inflight-insert-after-reconnect" to {
            val r = Replay(); r.start(); r.finishWork()
            val original = checkNotNull(r.currentInputConnection)
            checkNotNull(r.button())()
            val replacement = InputConnection()
            r.currentInputConnection = replacement
            r.finishWork(); r.tick()
            check(original.committed.isEmpty() && replacement.committed.isEmpty())
        },
        "protected-editor-never-loads-captions" to {
            val r = Replay()
            r.currentInputEditorInfo = EditorInfo(imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
            r.start(); r.finishWork(); r.tick()
            check(r.reads == 0 && r.button() == null)
        },
    )
    var passed = 0
    for ((name, test) in cases) {
        try { test(); println("PASS $name"); passed++ }
        catch (e: IllegalStateException) { println("FAIL $name: ${e.message}") }
    }
    println("RESULT $passed/${cases.size}")
    check(passed == cases.size)
}
