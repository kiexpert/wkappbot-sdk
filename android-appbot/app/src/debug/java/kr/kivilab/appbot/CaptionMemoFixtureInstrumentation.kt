package kr.kivilab.appbot

import android.app.Activity
import android.app.Instrumentation
import android.inputmethodservice.InputMethodService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.InputDevice
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Dedicated debug-only coordinating app/editor. No external app, clipboard data or persistent storage. */
class CaptionMemoFixtureActivity : Activity() {
    companion object { var instance: CaptionMemoFixtureActivity? = null; private set }
    lateinit var field: EditText
    lateinit var sameIdOther: EditText
    lateinit var protectedField: EditText
    lateinit var apply: Button
    private val doc = Any()
    private val otherDoc = Any()
    private val prefix = "앞:"
    private val suffix = ":뒤"
    private var revision = 10L
    private var watcher: ((String, Long) -> Unit)? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val store = CaptionMemoFixtureStore()
    private val selected = listOf("회의 API", "Memo item 3", "Test range 7", "Check identity 8").mapIndexed { i, s -> store.add(i + 1L, s) }
    private val ownerApproval = Any()
    private val confirmTap = Any()
    private val visibility = CaptionImeVisibility(store, { _, _, _, _ -> false }, { _, proof -> proof === ownerApproval })
    private val mirror = CaptionImeEditMirror(visibility, store, setOf("kr.kivilab.appbot.debug"),
        { editor, text, ack -> (ack.receipt as? InsertProof)?.let {
            it.editor == editor && it.text == text && it.anchor == ack.anchor && it.after == ack.postRevision &&
                CaptionMemoFixtureIme.instance?.isGeneration(editor.ime.lease.generation) == true
        } == true },
        { _, _, _ -> false }, // this fixture tests only explicit review after a manual external-style key
        { _, _, _ -> false },
        { editor, bounded -> (bounded.receipt as? RangeProof)?.let {
            it.editor == editor && it.range == bounded.range && it.text == bounded.exactText &&
                CaptionMemoFixtureIme.instance?.isGeneration(editor.ime.lease.generation) == true
        } == true },
        { _, receipt -> receipt === confirmTap },
    )
    private val session = checkNotNull(mirror.beginLocalOptIn(store.session))
    private var tracking: CaptionImeEditMirror.Track? = null // worker only
    private var anchorEnd: Int = 0 // worker only
    private var prompt: CaptionImeEditMirror.ExplicitPrompt? = null // worker only
    private var preparedEditor: CaptionImeEditMirror.Editor? = null // worker only
    @Volatile var phase = "idle"
        private set
    @Volatile var commits = 0
        private set
    var applyClicks = 0
        private set
    var sends = 0
        private set

    private data class InsertProof(val editor: CaptionImeEditMirror.Editor, val anchor: CaptionImeEditMirror.Range,
        val text: String, val after: Long)
    private data class RangeProof(val editor: CaptionImeEditMirror.Editor, val range: CaptionImeEditMirror.Range,
        val text: String)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        instance = this
        val parent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; isFocusableInTouchMode = true }
        fun editor(label: String, type: Int, sharedId: Int) = EditText(this).apply {
            id = sharedId
            hint = label
            inputType = type
            imeOptions = EditorInfo.IME_ACTION_SEND
            setSingleLine(true)
            setOnEditorActionListener { _, _, _ -> sends++; true }
            parent.addView(this)
        }
        val sameId = View.generateViewId()
        field = editor("Dedicated test memo", InputType.TYPE_CLASS_TEXT, sameId)
        sameIdOther = editor("Same ID, other memo", InputType.TYPE_CLASS_TEXT, sameId)
        protectedField = editor("Protected", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, View.generateViewId())
        field.setText(prefix + suffix)
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                revision++
                watcher?.invoke(s?.toString().orEmpty(), revision)
            }
        })
        apply = Button(this).apply { text = "수정 반영"; setOnClickListener { onApply() }; parent.addView(this) }
        setContentView(parent)
        parent.requestFocus()
        selected.forEach { row ->
            val p = checkNotNull(visibility.renderOwnerPrompt(TranscriptReviewPolicy.RowKey(store.session, row.id.sequence)))
            check(visibility.acceptExplicitOwnerPrompt(p, ownerApproval))
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        worker.shutdownNow()
        super.onDestroy()
    }

    internal fun rows(): List<CaptionImeInsertion.Row> = selected
    internal fun original(index: Int) = store.original(selected[index].id)
    internal fun revision(index: Int) = store.correction(selected[index].id)

    internal fun focus(target: EditText) {
        check(hasWindowFocus())
        target.requestFocus()
        target.setSelection(if (target === field) prefix.length else 0)
        target.post {
            if (target.hasFocus() && target.hasWindowFocus()) {
                getSystemService(InputMethodManager::class.java).showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
                if (android.os.Build.VERSION.SDK_INT >= 30) target.windowInsetsController?.show(WindowInsets.Type.ime())
            }
        }
    }

    internal fun resetPrimary() {
        check(phase == "mirrored" || phase == "denied" || phase == "idle")
        field.setText(prefix + suffix)
        focus(field)
        phase = "idle"
        apply.text = "수정 반영"
    }

    internal fun snapshot(): CaptionImeEditMirror.Editor? {
        val ime = CaptionMemoFixtureIme.instance ?: return null
        val live = ime.live() ?: return null
        val target = currentFocus as? EditText ?: return null
        val sel = CaptionImeEditMirror.Range(target.selectionStart, target.selectionEnd)
        return CaptionImeEditMirror.Editor(
            live.copy(selectionOrComposition = sel.start != sel.end),
            if (target === field) doc else otherDoc, target === field, !live.unlocked || live.privateHint,
            false, sel, if (target === field) revision else 1,
        )
    }

    /** Actual click in a native IME window enters here; worker may wait, never UI thread. */
    internal fun tapped(row: CaptionImeInsertion.Row, rendered: CaptionImeInsertion.EditorLease) {
        val before = snapshot() ?: return
        if (phase != "idle" || before.selection.start != prefix.length ||
            before.selection.end != prefix.length || field.text.toString() != prefix + suffix) return
        phase = "inserting"
        worker.execute {
            val result = runCatching {
                mirror.insertAndTrack(session, true, before, true, CaptionImeInsertion.Choice(rendered, row.id), row) { text ->
                    val ack = CompletableFuture<CaptionImeEditMirror.InsertOutcome>()
                    main.post {
                        val ime = CaptionMemoFixtureIme.instance
                        if (snapshot() != before || ime == null) {
                            ack.complete(CaptionImeEditMirror.InsertOutcome(false))
                        } else {
                            val range = CaptionImeEditMirror.Range(prefix.length, prefix.length + text.length)
                            watcher = { current, rev ->
                                watcher = null
                                val exact = current == prefix + text + suffix && rev == before.docRevision + 1 &&
                                    field.hasFocus() && snapshot()?.documentIdentity === doc
                                ack.complete(CaptionImeEditMirror.InsertOutcome(true, if (exact)
                                    CaptionImeEditMirror.InsertAck(range, before.docRevision, rev, text,
                                        InsertProof(before, range, text, rev)) else null))
                            }
                            commits++
                            if (!ime.commitOnce(before.ime.lease, text)) {
                                watcher = null
                                ack.complete(CaptionImeEditMirror.InsertOutcome(false))
                            }
                        }
                    }
                    try { ack.get(3, TimeUnit.SECONDS) } finally { main.post { watcher = null } }
                }
            }.getOrNull()
            tracking = result?.track
            anchorEnd = prefix.length + row.finalText.length
            prompt = null
            preparedEditor = null
            phase = if (tracking != null) "tracked" else "denied"
        }
    }

    private fun onApply() {
        applyClicks++
        val live = snapshot()
        val current = if (currentFocus === field) field.text.toString() else null
        worker.execute {
            val token = tracking
            if (live == null || current == null || token == null || live.documentIdentity !== doc ||
                !current.startsWith(prefix) || !current.endsWith(suffix) || !live.ime.visible) {
                phase = "denied"
                return@execute
            }
            val entered = current.substring(prefix.length, current.length - suffix.length)
            val span = CaptionImeEditMirror.Range(prefix.length, prefix.length + entered.length)
            if (span.end > anchorEnd || live.selection.start != span.end || live.selection.end != span.end) {
                phase = "denied"
                return@execute
            }

            val previousPrompt = prompt
            if (previousPrompt == null) {
                mirror.externalOrAmbiguousEdit(token)
                val view = CaptionImeEditMirror.BoundedView(span, live.docRevision, entered, RangeProof(live, span, entered))
                prompt = mirror.renderExplicitMirrorPreview(token, live, view)
                preparedEditor = live
                phase = if (prompt != null) "preview" else "denied"
                if (prompt != null) main.post { apply.text = "수정 반영 확인" }
                return@execute
            }
            val outcome = if (preparedEditor == live)
                mirror.confirmExplicitMirror(previousPrompt, live, confirmTap)
            else CaptionImeEditMirror.Outcome.NO_TRACKING
            prompt = null
            preparedEditor = null
            tracking = null
            phase = if (outcome == CaptionImeEditMirror.Outcome.MIRRORED) "mirrored" else "denied"
        }
    }
}

class CaptionMemoFixtureIme : InputMethodService() {
    companion object { var instance: CaptionMemoFixtureIme? = null; private set }
    @Volatile private var generation = 0L
    internal fun isGeneration(expected: Long) = generation == expected
    private var layout: LinearLayout? = null
    internal val buttons: List<Button> get() = layout?.let { l -> (0 until l.childCount).map { l.getChildAt(it) as Button } }.orEmpty()

    override fun onCreate() { super.onCreate(); instance = this }
    override fun onDestroy() { instance = null; super.onDestroy() }
    override fun onEvaluateInputViewShown() = true
    override fun onEvaluateFullscreenMode() = false
    override fun onCreateInputView(): View = LinearLayout(this).apply {
        window?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        layout = this
    }
    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        generation++
    }
    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        val panel = layout ?: return
        panel.removeAllViews()
        val rendered = live() ?: return
        if (rendered.kind != CaptionImeInsertion.Kind.VERIFIED_NORMAL_TEXT || rendered.privateHint) return
        CaptionMemoFixtureActivity.instance?.rows()?.forEach { row ->
            panel.addView(Button(this).apply {
                text = row.finalText
                setOnClickListener { CaptionMemoFixtureActivity.instance?.tapped(row, rendered.lease) }
            })
        }
    }
    override fun onFinishInputView(finishingInput: Boolean) {
        generation++
        layout?.removeAllViews()
        super.onFinishInputView(finishingInput)
    }
    override fun onFinishInput() {
        generation++
        super.onFinishInput()
    }
    internal fun live(): CaptionImeInsertion.Editor? {
        val info = currentInputEditorInfo ?: return null
        val ic = currentInputConnection ?: return null
        if (info.packageName != packageName || packageName != "kr.kivilab.appbot.debug") return null
        val plain = info.inputType and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION) == InputType.TYPE_CLASS_TEXT
        val kind = if (plain) CaptionImeInsertion.Kind.VERIFIED_NORMAL_TEXT else CaptionImeInsertion.Kind.UNKNOWN
        val locked = getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
        return CaptionImeInsertion.Editor(CaptionImeInsertion.EditorLease(generation, info.packageName, info.fieldId, ic),
            kind, isInputViewShown, !locked, info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0, false)
    }
    internal fun commitOnce(expected: CaptionImeInsertion.EditorLease, text: String): Boolean {
        val current = live() ?: return false
        val ic = currentInputConnection ?: return false
        if (current.lease != expected || current.lease.connectionIdentity !== ic ||
            current.kind != CaptionImeInsertion.Kind.VERIFIED_NORMAL_TEXT || !current.visible ||
            !current.unlocked || current.privateHint) return false
        return ic.commitText(text, 1)
    }
}

private class CaptionMemoFixtureStore : CaptionImeVisibility.Store, CaptionImeEditMirror.Archive {
    val session = FinalTranscriptStore.Session(1, 10)
    private val originals = mutableMapOf<CaptionImeInsertion.RowId, FinalTranscriptStore.Final>()
    private val allowed = linkedMapOf<CaptionImeInsertion.RowId, CaptionImeInsertion.Row>()
    private val corrections = mutableMapOf<CaptionImeInsertion.RowId, CaptionImeEditMirror.Anchor>()
    fun add(seq: Long, text: String): CaptionImeInsertion.Row = CaptionImeInsertion.Row(CaptionImeInsertion.RowId(1, seq), text).also {
        originals[it.id] = FinalTranscriptStore.Final(session, seq, 2, text)
    }
    @Synchronized fun original(id: CaptionImeInsertion.RowId) = originals[id]?.text
    @Synchronized fun correction(id: CaptionImeInsertion.RowId) = corrections[id]
    override fun readFinal(key: TranscriptReviewPolicy.RowKey) =
        originals[CaptionImeInsertion.RowId(key.session.id, key.sequence)]?.takeIf { it.session == key.session }
    override fun readReview(key: TranscriptReviewPolicy.RowKey): TranscriptReviewPolicy.Record? = null
    override fun writeReviewIfCurrent(original: FinalTranscriptStore.Final, expected: Long?, next: TranscriptReviewPolicy.Record) = false
    override fun saveImeEligibility(original: FinalTranscriptStore.Final, runtime: CaptionImeVisibility.Runtime?, revision: Long?, displayedText: String?): Boolean {
        val id = CaptionImeInsertion.RowId(original.session.id, original.sequence)
        if (runtime != null || originals[id] != original || displayedText != original.text) return false
        allowed[id] = CaptionImeInsertion.Row(id, checkNotNull(displayedText))
        return true
    }
    override fun removeAutomaticOrQuarantine(original: FinalTranscriptStore.Final, runtime: CaptionImeVisibility.Runtime, knownGhost: Boolean) = Unit
    override fun isQuarantined(key: TranscriptReviewPolicy.RowKey) = false
    override fun eligibleImeRows(eligibility: CaptionImeVisibility.Eligibility) = if (eligibility.ownerEntries) allowed.values.toList() else emptyList()
    @Synchronized override fun readAnchor(row: CaptionImeInsertion.RowId) =
        originals[row]?.let { corrections[row] ?: CaptionImeEditMirror.Anchor(it, 0, null) }
    @Synchronized override fun appendMirrorIfCurrent(expected: CaptionImeEditMirror.Anchor, nextRevision: Long, correctedText: String): Boolean {
        val id = CaptionImeInsertion.RowId(expected.immutable.session.id, expected.immutable.sequence)
        if (readAnchor(id) != expected || nextRevision != expected.revision + 1) return false
        corrections[id] = expected.copy(revision = nextRevision, lastMirroredText = correctedText)
        return true
    }
}

class CaptionMemoFixtureInstrumentation : Instrumentation() {
    private var enabled = false
    override fun onCreate(args: Bundle?) {
        super.onCreate(args)
        enabled = args?.getString("mode") == "synthetic-owned-memo-only"
        start()
    }

    override fun onStart() {
        val out = runCatching {
            check(enabled) { "Explicit synthetic memo fixture opt-in is required" }
            val a = startActivitySync(android.content.Intent(targetContext, CaptionMemoFixtureActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as CaptionMemoFixtureActivity
            val clipboard = a.getSystemService(android.content.ClipboardManager::class.java)
            var clipboardChanges = 0
            val listener = android.content.ClipboardManager.OnPrimaryClipChangedListener { clipboardChanges++ }
            runOnMainSync { clipboard.addPrimaryClipChangedListener(listener) }
            try {
                waitFor("memo foreground") { a.hasWindowFocus() }
                runOnMainSync { a.focus(a.field) }
                val original = listOf("회의 API", "Memo item 3")
                val corrected = listOf("회의 APJ", "Memo item 4")
                for (i in original.indices) {
                    var row: View? = null
                    waitFor("exact native IME synthetic memo row") {
                        row = CaptionMemoFixtureIme.instance?.buttons?.singleOrNull { it.text.toString() == original[i] }
                        row?.let { it.isAttachedToWindow && it.isShown && it.getGlobalVisibleRect(android.graphics.Rect()) } == true
                    }
                    nativeTap(checkNotNull(row), requireIme = true)
                    waitFor("tracked exact native insert and memo text") {
                        a.phase == "tracked" && a.field.text.toString() == "앞:" + original[i] + ":뒤"
                    }
                    runOnMainSync { a.field.setSelection(2 + original[i].length) }
                    sendKeyDownUpSync(KeyEvent.KEYCODE_DEL)
                    sendKeyDownUpSync(if (i == 0) KeyEvent.KEYCODE_J else KeyEvent.KEYCODE_4)
                    waitFor("manual key edited only own span without archiving yet") {
                        val text = a.field.text.toString()
                        (text == "앞:" + corrected[i] + ":뒤" ||
                            (i == 0 && text == "앞:회의 APj:뒤")) && a.revision(i) == null
                    }
                    nativeTap(a.apply, requireIme = false)
                    waitFor("explicit private preview before approval") { a.phase == "preview" && a.revision(i) == null && a.apply.text == "수정 반영 확인" }
                    nativeTap(a.apply, requireIme = false)
                    waitFor("exactly one private revision; immutable original and editor unchanged") {
                        val revised = a.revision(i)
                        a.phase == "mirrored" && a.original(i) == original[i] && revised?.revision == 1L &&
                            ("앞:" + revised.lastMirroredText + ":뒤") == a.field.text.toString() && a.commits == i + 1
                    }
                    runOnMainSync { a.resetPrimary() }
                }
                insertNegativeFixture(a, "Test range 7")
                runOnMainSync { a.field.setSelection(1) }
                sendKeyDownUpSync(KeyEvent.KEYCODE_X)
                waitFor("foreign edit demonstrably modifies the prefix") {
                    !a.field.text.toString().startsWith("앞:") && a.phase == "tracked"
                }
                nativeTap(a.apply, requireIme = false)
                waitFor("active tracked copy rejects a genuine foreign prefix edit") {
                    a.phase == "denied" && a.revision(2) == null && a.original(2) == "Test range 7"
                }
                runOnMainSync { a.resetPrimary() }
                insertNegativeFixture(a, "Check identity 8")
                runOnMainSync { a.focus(a.sameIdOther) }
                waitFor("same view ID but different memo editor") {
                    a.sameIdOther.hasFocus() && a.sameIdOther.id == a.field.id
                }
                nativeTap(a.apply, requireIme = false)
                waitFor("same-ID wrong document denied") {
                    a.phase == "denied" && a.sameIdOther.text.isEmpty() && a.revision(3) == null
                }
                runOnMainSync { a.focus(a.protectedField) }
                waitFor("protected editor has no caption") {
                    a.protectedField.hasFocus() && CaptionMemoFixtureIme.instance?.buttons?.isEmpty() == true
                }
                var clicks = 0
                runOnMainSync { clicks = a.applyClicks }
                nativeTap(a.apply, requireIme = false)
                waitFor("protected synthetic touch and no external effect") {
                    a.applyClicks == clicks + 1 && a.phase == "denied" && a.protectedField.text.isEmpty() &&
                        a.sends == 0 && clipboardChanges == 0 && a.commits == 4 &&
                        a.revision(0)?.revision == 1L && a.revision(1)?.revision == 1L &&
                        a.revision(2) == null && a.revision(3) == null
                }
            } finally {
                runOnMainSync { clipboard.removePrimaryClipChangedListener(listener); a.finish() }
            }
        }
        out.fold(
            onSuccess = { finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "Synthetic memo edit mirror passed.") }) },
            onFailure = { failure -> finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", failure.stackTraceToString()) }) },
        )
    }

    private fun insertNegativeFixture(a: CaptionMemoFixtureActivity, text: String) {
        var row: View? = null
        waitFor("negative control exact row in actual IME") {
            row = CaptionMemoFixtureIme.instance?.buttons?.singleOrNull { it.text.toString() == text }
            a.field.hasFocus() && row?.isShown == true
        }
        nativeTap(checkNotNull(row), requireIme = true)
        waitFor("negative control starts with genuinely tracked copy") {
            a.phase == "tracked" && a.field.text.toString() == "앞:" + text + ":뒤"
        }
    }

    private fun waitFor(label: String, block: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 8_000L
        do {
            var valid = false
            runOnMainSync { valid = block() }
            if (valid) return
            SystemClock.sleep(40)
        } while (SystemClock.uptimeMillis() < until)
        error("Timed out: $label")
    }

    private fun nativeTap(button: View, requireIme: Boolean) {
        val automation = checkNotNull(getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES))
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        fun candidate(): android.graphics.Rect? {
            var b: android.graphics.Rect? = null
            runOnMainSync {
                val r = android.graphics.Rect()
                val offset = android.graphics.Point()
                if (button.isAttachedToWindow && button.isShown && button.getGlobalVisibleRect(r, offset)) {
                    val location = IntArray(2)
                    button.getLocationOnScreen(location)
                    r.offset(location[0] - offset.x, location[1] - offset.y)
                    b = r
                }
            }
            val bounds = b ?: return null
            val imes = automation.windows.orEmpty().filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            if (!requireIme) return bounds.takeIf {
                imes.none { w -> android.graphics.Rect().also(w::getBoundsInScreen).contains(bounds.centerX(), bounds.centerY()) }
            }
            return imes.mapNotNull { w ->
                android.graphics.Rect().also(w::getBoundsInScreen).takeIf { it.intersect(bounds) && it.width() >= 8 && it.height() >= 8 }
            }.singleOrNull()
        }
        var target: android.graphics.Rect? = null
        var previous: android.graphics.Rect? = null
        var stable = 0
        val until = SystemClock.uptimeMillis() + 8000L
        while (SystemClock.uptimeMillis() < until) {
            val next = candidate()
            stable = if (next != null && next == previous) stable + 1 else if (next != null) 1 else 0
            previous = next
            if (stable >= 4) { target = next; break }
            SystemClock.sleep(75)
        }
        val bounds = checkNotNull(target) { "No stable visible bound for fixture tap" }
        val down = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
            e.source = InputDevice.SOURCE_TOUCHSCREEN
            try { check(automation.injectInputEvent(e, true)) } finally { e.recycle() }
            if (action == MotionEvent.ACTION_DOWN) SystemClock.sleep(75)
        }
    }
}
