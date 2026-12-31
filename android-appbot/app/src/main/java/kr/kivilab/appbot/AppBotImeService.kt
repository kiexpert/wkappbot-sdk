package kr.kivilab.appbot

import android.database.sqlite.SQLiteException
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors
import kr.kivilab.appbot.ui.PrivateDictationArchive
import kr.kivilab.appbot.ui.WhisperImeReviewHint
import kr.kivilab.appbot.ui.WhisperReviewStore
import org.json.JSONObject

/**
 * Bundled IME (InputMethodService) for text entry, composing and key events.
 * Methods used by the MCP server: typeText, finishComposing, sendKey, deleteBefore.
 */
class AppBotImeService : InputMethodService() {

    companion object {
        @Volatile
        var instance: AppBotImeService? = null
            private set
    }

    private val ui = Handler(Looper.getMainLooper())
    private val archiveIo = Executors.newSingleThreadExecutor()
    private var editorEpoch = 0L
    private var viewActive = false
    private var loading = false
    private var inserting = false
    private var strip: LinearLayout? = null
    private var stripHeader: TextView? = null
    private var renderedHint = WhisperImeReviewHint()
    private var rendered = emptyList<PrivateDictationArchive.Entry>()
    private val imeTextCommit = ImeTextCommit()
    private val refresh = Runnable { loadStrip() }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        resetStrip()
        strip = null
        stripHeader = null
        archiveIo.shutdownNow()
        instance = null
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        val host = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        stripHeader = TextView(this).apply {
            text = "AppBot IME active"
            textSize = 12f
            setPadding(16, 2, 16, 2)
        }
        host.addView(stripHeader!!)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        val scroller = HorizontalScrollView(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            addView(row)
        }
        strip = row
        rendered = emptyList()
        renderedHint = WhisperImeReviewHint()
        host.addView(scroller)
        if (viewActive) loadStrip()
        return host
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        resetStrip()
        super.onStartInput(info, restarting)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        resetStrip()
        viewActive = true
        loadStrip()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        resetStrip()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        resetStrip()
        super.onFinishInput()
    }

    override fun onUnbindInput() {
        resetStrip()
        super.onUnbindInput()
    }

    private fun resetStrip() {
        imeTextCommit.clear()
        editorEpoch++
        viewActive = false
        loading = false
        inserting = false
        rendered = emptyList()
        renderedHint = WhisperImeReviewHint()
        stripHeader?.text = renderedHint.header()
        ui.removeCallbacks(refresh)
        strip?.removeAllViews()
    }

    private fun acceptsCaptions(info: EditorInfo?): Boolean {
        if (!viewActive || info == null || info.packageName.isNullOrBlank()) return false
        if (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0) return false
        if (info.inputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return false
        return when (info.inputType and InputType.TYPE_MASK_VARIATION) {
            InputType.TYPE_TEXT_VARIATION_NORMAL,
            InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE,
            InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE -> true
            else -> false
        }
    }

    private fun clearStripButtons() {
        rendered = emptyList()
        renderedHint = WhisperImeReviewHint()
        stripHeader?.text = renderedHint.header()
        strip?.removeAllViews()
    }

    private fun scheduleStripRefresh() {
        if (!viewActive) return
        ui.removeCallbacks(refresh)
        ui.postDelayed(refresh, 1000)
    }

    private fun loadStrip() {
        val row = strip ?: return
        if (!viewActive || loading || inserting) return
        val expectedEditor = currentInputEditorInfo
        if (expectedEditor != null && !acceptsCaptions(expectedEditor)) {
            clearStripButtons()
            return
        }
        val expectedConnection = currentInputConnection
        if (expectedEditor == null || expectedConnection == null) {
            clearStripButtons()
            scheduleStripRefresh()
            return
        }
        val epoch = editorEpoch
        loading = true
        archiveIo.execute {
            val next = latestCaptions()
            val hint = latestReviewHint(next)
            ui.post {
                if (editorEpoch != epoch) return@post
                loading = false
                if (row !== strip || !acceptsCaptions(currentInputEditorInfo) ||
                    expectedEditor !== currentInputEditorInfo || expectedConnection !== currentInputConnection) {
                    clearStripButtons()
                    scheduleStripRefresh()
                    return@post
                }
                if (rendered != next || renderedHint.markedPositions != hint.markedPositions) {
                    row.removeAllViews()
                    rendered = next
                    for ((position, entry) in next.withIndex()) row.addView(Button(this).apply {
                        text = hint.label(position, entry.displayedText())
                        contentDescription = entry.displayedText()
                        maxLines = 2
                        maxWidth = (240 * resources.displayMetrics.density).toInt()
                        setOnClickListener { insertCaption(entry, epoch, expectedEditor, expectedConnection) }
                    })
                }
                renderedHint = hint
                stripHeader?.text = hint.header()
                scheduleStripRefresh()
            }
        }
    }

    private fun latestCaptions(): List<PrivateDictationArchive.Entry> = try {
        PrivateDictationArchive.openExisting(applicationContext)?.use { it.imeNine() }.orEmpty()
    } catch (_: SQLiteException) { emptyList() }

    /** Called only on the archive worker after the editor's privacy gate. No pending/candidate text is returned. */
    private fun latestReviewHint(eligible: List<PrivateDictationArchive.Entry>): WhisperImeReviewHint {
        val facts = WhisperReviewStore.current.snapshot().map {
            WhisperImeReviewHint.Fact(WhisperImeReviewHint.Key(it.key.session, it.key.sequence, it.key.spokenAt), it.uncertain)
        }
        if (facts.isEmpty()) return WhisperImeReviewHint()
        fun row(entry: PrivateDictationArchive.Entry) = WhisperImeReviewHint.Row(
            WhisperImeReviewHint.Key(entry.session(), entry.sequence(), entry.spokenAt()),
            entry.revision(), entry.eligible(), entry.correction() != null,
        )
        return try {
            val recent = PrivateDictationArchive.openExisting(applicationContext)?.use { it.recent(9) }.orEmpty()
            WhisperImeReviewHint.project(eligible.map(::row), recent.map(::row), facts)
        } catch (_: SQLiteException) { WhisperImeReviewHint() }
    }

    private fun insertCaption(
        entry: PrivateDictationArchive.Entry,
        epoch: Long,
        editor: EditorInfo,
        connection: InputConnection,
    ) {
        if (editorEpoch != epoch || inserting) return
        if (editor !== currentInputEditorInfo || connection !== currentInputConnection ||
            !acceptsCaptions(currentInputEditorInfo)) {
            clearStripButtons()
            scheduleStripRefresh()
            return
        }
        inserting = true
        ui.removeCallbacks(refresh)
        archiveIo.execute {
            val current = latestCaptions().any { it == entry }
            ui.post {
                if (editorEpoch != epoch) return@post
                inserting = false
                if (current && acceptsCaptions(currentInputEditorInfo) &&
                    editor === currentInputEditorInfo && connection === currentInputConnection) {
                    // Do not retry a failed or invalid connection, and never send an editor action.
                    // commitText replaces the editor's composing region, so finish it first: the Korean
                    // word still being composed (and its spacing) stays, then the caption follows it.
                    try {
                        imeTextCommit.insertCaption(
                            entry.displayedText(),
                            beginBatchEdit = { connection.beginBatchEdit() },
                            endBatchEdit = { connection.endBatchEdit() },
                            finishComposing = { connection.finishComposingText() },
                            commit = { value, cursor -> connection.commitText(value, cursor) },
                        )
                    } catch (_: RuntimeException) { }
                }
                loadStrip()
            }
        }
    }

    /**
     * Type text into the current input connection.
     * @param text text to type
     * @param compose if true, use setComposingText; otherwise commitText
     * @return JSON string {ok:true,len:N} or {ok:false,error:...}
     */
    fun typeText(text: String, compose: Boolean = false): String {
        val ic = currentInputConnection ?: run {
            imeTextCommit.clear()
            return jsonError("no input connection")
        }
        return try {
            val accepted = if (compose) imeTextCommit.compose(text) { value, cursor -> ic.setComposingText(value, cursor) }
                else imeTextCommit.commit(
                    text,
                    beginBatchEdit = { ic.beginBatchEdit() },
                    endBatchEdit = { ic.endBatchEdit() },
                    finishComposing = { ic.finishComposingText() },
                    commit = { value, cursor -> ic.commitText(value, cursor) },
                )
            if (accepted) JSONObject().put("ok", true).put("len", text.length).toString()
            else jsonError("editor rejected text")
        } catch (e: Exception) {
            jsonError(e.message ?: "unknown error")
        }
    }

    /**
     * Finish composing (commit any pending composition).
     * @return JSON string {ok:true} or {ok:false,error:...}
     */
    fun finishComposing(): String {
        val ic = currentInputConnection ?: return jsonError("no input connection")
        imeTextCommit.clear()
        return try {
            ic.finishComposingText()
            JSONObject().put("ok", true).toString()
        } catch (e: Exception) {
            jsonError(e.message ?: "unknown error")
        }
    }

    /**
     * Send a key event (by name or keycode).
     * Supported names: ENTER, DEL, TAB, SPACE, BACK, DPAD_UP, DPAD_DOWN, DPAD_LEFT, DPAD_RIGHT.
     * Numeric keycodes are also accepted.
     * @param name key name or keycode
     * @return JSON string {ok:true} or {ok:false,error:...}
     */
    fun sendKey(name: String): String {
        val ic = currentInputConnection ?: return jsonError("no input connection")
        val keyCode = when (name.uppercase()) {
            "ENTER" -> KeyEvent.KEYCODE_ENTER
            "DEL", "DELETE" -> KeyEvent.KEYCODE_DEL
            "TAB" -> KeyEvent.KEYCODE_TAB
            "SPACE" -> KeyEvent.KEYCODE_SPACE
            "BACK" -> KeyEvent.KEYCODE_BACK
            "DPAD_UP" -> KeyEvent.KEYCODE_DPAD_UP
            "DPAD_DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
            "DPAD_LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
            "DPAD_RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
            else -> try {
                name.toInt()
            } catch (e: NumberFormatException) {
                return jsonError("unknown key name: $name")
            }
        }
        imeTextCommit.clear()
        return try {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            JSONObject().put("ok", true).toString()
        } catch (e: Exception) {
            jsonError(e.message ?: "unknown error")
        }
    }

    /**
     * Delete text before the cursor.
     * @param n number of characters to delete
     * @return JSON string {ok:true} or {ok:false,error:...}
     */
    fun deleteBefore(n: Int): String {
        val ic = currentInputConnection ?: return jsonError("no input connection")
        imeTextCommit.clear()
        return try {
            ic.deleteSurroundingText(n, 0)
            JSONObject().put("ok", true).toString()
        } catch (e: Exception) {
            jsonError(e.message ?: "unknown error")
        }
    }

    private fun jsonError(msg: String): String {
        return JSONObject().put("ok", false).put("error", msg).toString()
    }
}
