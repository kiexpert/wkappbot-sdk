package kr.kivilab.appbot

import android.accessibilityservice.AccessibilityServiceInfo
import android.view.WindowInsets
import android.view.accessibility.AccessibilityWindowInfo
import android.app.Activity
import android.app.Instrumentation
import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.inputmethodservice.InputMethodService
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.TextView

/** Standalone debug fixture; no archive, microphone, networking, A11y service, or AppBot MCP. */
class CaptionFixtureActivity : Activity() {
    lateinit var one: EditText
    lateinit var two: EditText
    lateinit var sensitive: EditText
    var sendCount = 0
        private set

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
        }
        fun field(name: String, type: Int) = EditText(this).apply {
            id = View.generateViewId()
            hint = name
            inputType = type
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, _, _ -> sendCount++; true }
            content.addView(this)
        }
        one = field("Fixture editor one", InputType.TYPE_CLASS_TEXT)
        two = field("Fixture editor two", InputType.TYPE_CLASS_TEXT)
        sensitive = field("Fixture password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        setContentView(content)
        content.requestFocus()
    }

    var showSoftInputAccepted: Boolean? = null
        private set

    fun focus(field: EditText) {
        check(hasWindowFocus()) { "fixture Activity must own window focus before IME request" }
        field.requestFocus()
        field.post {
            if (field.hasFocus() && field.hasWindowFocus()) {
                val imm = getSystemService(InputMethodManager::class.java)
                showSoftInputAccepted = imm.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    field.windowInsetsController?.show(WindowInsets.Type.ime())
                }
                android.util.Log.i("CaptionFixture", "request IME field=${field.id}" +
                    " active=${imm.isActive(field)} accepted=$showSoftInputAccepted")
            }
        }
    }
}

/** The emulator must explicitly select this test IME, not the real AppBot IME. */
class CaptionFixtureIme : InputMethodService() {
    companion object { var instance: CaptionFixtureIme? = null; private set }
    private var generation = 0L
    private var physicalView: LinearLayout? = null
    private var finalStrip: HorizontalScrollView? = null
    private var previewView: TextView? = null
    var previewVisibleNs: Long = 0
        private set
    var finalVisibleNs: Long = 0
        private set
    var previewInputNs: Long = 0
        private set
    var utteranceEndNs: Long = 0
        private set
    var touchEvents = 0
        private set
    var tapCallbacks = 0
        private set
    private var commitCalls = 0
    private var commitAccepted: Boolean? = null
    private var lastTapState = "none"

    fun diagnostics(): String =
        "imeShown=$isInputViewShown generation=$generation activeField=${currentInputEditorInfo?.fieldId}" +
            " imeWindowFocus=${physicalView?.hasWindowFocus()} rows=${visibleRows.size}" +
            " touch=$touchEvents tap=$tapCallbacks commitCalls=$commitCalls" +
            " commitAccepted=$commitAccepted lease=[$lastTapState]"
    private val rows = (1L..12).map {
        CaptionImeInsertion.Row(CaptionImeInsertion.RowId(1, it), "검증 문장 $it")
    }.toMutableList()
    private val interim = "표시 금지: 미확정"
    var lastDetachedButton: Button? = null
        private set
    val visibleRows: List<Button> get() = physicalView?.let { v ->
        (0 until v.childCount).map { v.getChildAt(it) as Button }
    }.orEmpty()

    override fun onCreate() { super.onCreate(); instance = this; android.util.Log.i("CaptionFixture", "fixture IME service created") }
    override fun onDestroy() { instance = null; super.onDestroy() }

    override fun onEvaluateFullscreenMode() = false
    override fun onEvaluateInputViewShown() = true
    override fun onCreateInputView(): View {
        // Capture protection only. A dedicated AppBot forwarding test is still required.
        window?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        val strip = HorizontalScrollView(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            addView(list)
        }
        val preview = TextView(this).apply {
            isClickable = false
            isFocusable = false
            visibility = View.GONE
        }
        physicalView = list
        finalStrip = strip
        previewView = preview
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Deliberately force an RTL parent to prove that transcript chronology
            // does not flip with surrounding layout direction.
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(preview)
            addView(strip, LinearLayout.LayoutParams(-1, -2))
        }
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        generation++
    }
    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        render()
    }
    override fun onFinishInputView(finishingInput: Boolean) {
        invalidate()
        super.onFinishInputView(finishingInput)
    }
    override fun onFinishInput() {
        invalidate()
        super.onFinishInput()
    }

    private fun invalidate() {
        generation++
        lastDetachedButton = visibleRows.firstOrNull() ?: lastDetachedButton
        physicalView?.removeAllViews()
        previewView?.apply { text = ""; visibility = View.GONE }
    }

    fun showSyntheticInterim() {
        previewInputNs = SystemClock.elapsedRealtimeNanos()
        previewVisibleNs = 0
        previewView?.apply {
            text = interim
            visibility = View.VISIBLE
            afterVisibleDraw(this) { previewVisibleNs = SystemClock.elapsedRealtimeNanos() }
        }
    }

    fun previewIsSeparate(): Boolean =
        previewView?.let { it.isShown && !it.isClickable && !it.isFocusable &&
            it.text.toString() == interim && visibleRows.none { row -> row.text.toString() == interim } } == true

    fun finishSyntheticUtterance() {
        utteranceEndNs = SystemClock.elapsedRealtimeNanos()
        previewView?.apply { text = ""; visibility = View.GONE }
        rows.add(CaptionImeInsertion.Row(CaptionImeInsertion.RowId(1, 13L), "검증 문장 13"))
        render()
        visibleRows.firstOrNull()?.let { newest ->
            afterVisibleDraw(newest) {
                if (newest.isEnabled && newest.isClickable) finalVisibleNs = SystemClock.elapsedRealtimeNanos()
            }
        }
    }

    private fun afterVisibleDraw(view: View, callback: () -> Unit) {
        view.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (view.isAttachedToWindow && view.isShown && view.getGlobalVisibleRect(Rect())) {
                    view.viewTreeObserver.removeOnPreDrawListener(this)
                    callback()
                }
                return true
            }
        })
    }

    fun firstTwoIncreaseInPhysicalX(): Boolean {
        val items = visibleRows
        if (items.size != 9 || finalStrip?.scrollX != 0 || physicalView?.layoutDirection !=
            View.LAYOUT_DIRECTION_LTR || finalStrip?.layoutDirection != View.LAYOUT_DIRECTION_LTR
        ) return false
        val first = IntArray(2)
        val second = IntArray(2)
        if (!items[0].getGlobalVisibleRect(Rect()) || !items[1].getGlobalVisibleRect(Rect())) return false
        items[0].getLocationOnScreen(first)
        items[1].getLocationOnScreen(second)
        return first[0] < second[0] && physicalView?.parent?.let { it is HorizontalScrollView &&
            (it.parent as? LinearLayout)?.layoutDirection == View.LAYOUT_DIRECTION_RTL } == true
    }

    private fun current(): CaptionImeInsertion.Editor? {
        val info = currentInputEditorInfo ?: return null
        val connection = currentInputConnection ?: return null
        if (info.packageName != packageName) return null // fixture cannot target other apps
        val isPlain = info.inputType and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION) ==
            InputType.TYPE_CLASS_TEXT
        val kind = if (isPlain) CaptionImeInsertion.Kind.VERIFIED_NORMAL_TEXT
            else CaptionImeInsertion.Kind.UNKNOWN
        return CaptionImeInsertion.Editor(
            CaptionImeInsertion.EditorLease(generation, info.packageName, info.fieldId, connection),
            kind = kind, visible = isInputViewShown,
            unlocked = getSystemService(KeyguardManager::class.java).isKeyguardLocked.not(),
            privateHint = info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0,
            selectionOrComposition = info.initialSelStart != info.initialSelEnd,
        )
    }

    private fun render() {
        val panel = physicalView ?: return
        lastDetachedButton = visibleRows.firstOrNull() ?: lastDetachedButton
        panel.removeAllViews()
        val rendered = current() ?: return
        if (rendered.kind != CaptionImeInsertion.Kind.VERIFIED_NORMAL_TEXT || rendered.privateHint) return
        val recent = rows.takeLast(9).asReversed()
        for (row in recent) {
            panel.addView(Button(this).apply {
                text = if (row.id.sequence == 12L) "B: ${row.finalText}" else row.finalText
                setOnTouchListener { _, _ -> touchEvents++; false }
                setOnClickListener {
                    tapCallbacks++
                    val active = current()
                    val connection = currentInputConnection
                    lastTapState = "renderGen=${rendered.lease.generation}" +
                        " liveGen=${active?.lease?.generation} renderField=${rendered.lease.fieldId}" +
                        " liveField=${active?.lease?.fieldId} visible=${active?.visible}" +
                        " unlocked=${active?.unlocked} private=${active?.privateHint}" +
                        " selection=${active?.selectionOrComposition} kind=${active?.kind}" +
                        " sameConnection=${rendered.lease.connectionIdentity === active?.lease?.connectionIdentity}"
                    if (active == null || connection == null || active.lease.connectionIdentity !== connection) {
                        return@setOnClickListener
                    }
                    CaptionImeInsertion.insert(true,
                        CaptionImeInsertion.Choice(rendered.lease, row.id),
                        active, rows.takeLast(9).asReversed(),
                    ) { text ->
                        commitCalls++
                        connection.commitText(text, 1).also { commitAccepted = it }
                    }
                }
            })
        }
        finalStrip?.let { strip ->
            strip.scrollTo(0, 0)
            strip.post { if (strip.isAttachedToWindow) strip.scrollTo(0, 0) }
        }
        check(visibleRows.none { it.text.toString() == interim })
    }

    private fun dp(px: Int) = (px * resources.displayMetrics.density).toInt()
}

/** Uses only framework instrumentation; executes on a disposable emulator, never a real phone. */
class CaptionFixtureInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        var activity: CaptionFixtureActivity? = null
        try {
            val a = startActivitySync(Intent(targetContext, CaptionFixtureActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as CaptionFixtureActivity
            activity = a
            val cm = a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            var clipboardChanges = 0
            val watcher = ClipboardManager.OnPrimaryClipChangedListener { clipboardChanges++ }
            runOnMainSync { cm.addPrimaryClipChangedListener(watcher) }
            try {
                waitFor("fixture Activity window focus before requesting IME") { a.hasWindowFocus() }
                runOnMainSync { a.focus(a.one) }
                waitFor("selected test IME and nine visible model rows") {
                    val visibleRows = CaptionFixtureIme.instance?.visibleRows.orEmpty()
                    CaptionFixtureIme.instance?.firstTwoIncreaseInPhysicalX() == true &&
                        a.one.hasFocus() && visibleRows.firstOrNull()?.let { it.isAttachedToWindow &&
                        it.isShown && it.getGlobalVisibleRect(Rect()) } == true &&
                        visibleRows.map { it.text.toString() } ==
                            (12 downTo 4).map { if (it == 12) "B: 검증 문장 12" else "검증 문장 $it" }
                }
                var button: Button? = null
                runOnMainSync { button = CaptionFixtureIme.instance!!.visibleRows.first() }
                val stale = checkNotNull(button)
                tap(a, stale)
                waitFor("native touch delivered to caption view") {
                    CaptionFixtureIme.instance?.tapCallbacks == 1
                }
                waitFor("exact selected caption in editor one only") {
                    a.one.text.toString() == "검증 문장 12" && a.two.text.isEmpty() &&
                        a.sensitive.text.isEmpty() && a.sendCount == 0 && clipboardChanges == 0
                }
                runOnMainSync { CaptionFixtureIme.instance!!.showSyntheticInterim() }
                waitFor("in-progress preview rendered separately without insertion") {
                    val ime = CaptionFixtureIme.instance!!
                    ime.previewVisibleNs > ime.previewInputNs && ime.previewIsSeparate() &&
                        ime.visibleRows.size == 9 && a.one.text.toString() == "검증 문장 12" &&
                        a.sendCount == 0 && clipboardChanges == 0
                }
                runOnMainSync { CaptionFixtureIme.instance!!.finishSyntheticUtterance() }
                waitFor("new final activated left of prior under RTL with no automatic insertion") {
                    val ime = CaptionFixtureIme.instance!!
                    ime.finalVisibleNs > ime.utteranceEndNs && !ime.previewIsSeparate() &&
                        ime.firstTwoIncreaseInPhysicalX() &&
                        ime.visibleRows.map { it.text.toString() } ==
                            (13 downTo 5).map { if (it == 12) "B: 검증 문장 12" else "검증 문장 $it" } &&
                        a.one.text.toString() == "검증 문장 12"
                }
                var timing = ""
                runOnMainSync {
                    val ime = CaptionFixtureIme.instance!!
                    timing = "Synthetic UI only: input-to-preview-predraw-ns=" +
                        (ime.previewVisibleNs - ime.previewInputNs) +
                        " utterance-end-to-enabled-final-predraw-ns=" +
                        (ime.finalVisibleNs - ime.utteranceEndNs)
                }
                runOnMainSync { a.focus(a.two) }
                waitFor("a different editor has rebound all caption buttons") {
                    a.two.hasFocus() && CaptionFixtureIme.instance?.visibleRows?.firstOrNull()
                        ?.let { it !== stale } == true
                }
                runOnMainSync { stale.performClick() }
                waitFor("stale callback cannot insert into editor two") {
                    a.two.text.isEmpty() && a.one.text.toString() == "검증 문장 12"
                }
                runOnMainSync { a.focus(a.sensitive) }
                waitFor("password hides captions") {
                    a.sensitive.hasFocus() && CaptionFixtureIme.instance?.visibleRows?.isEmpty() == true
                }
                runOnMainSync {
                    stale.performClick()
                    check(a.sensitive.text.isEmpty() && a.sendCount == 0 && clipboardChanges == 0)
                }
                finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "Caption IME fixture passed."); putString("timing", timing) })
            } catch (failure: Throwable) {
                var details = ""
                runOnMainSync {
                    details = "appFocus=${a.hasWindowFocus()} targetFocus=${a.one.hasFocus()}" +
                        " targetField=${a.one.id} matches=${a.one.text.toString() == "검증 문장 12"}" +
                        " otherEmpty=${a.two.text.isEmpty()} privateEmpty=${a.sensitive.text.isEmpty()}" +
                        " showAccepted=${a.showSoftInputAccepted} insets=" +
                        a.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) +
                        " send=${a.sendCount} clipboardEvents=$clipboardChanges ${CaptionFixtureIme.instance?.diagnostics()}"
                }
                throw IllegalStateException("Synthetic fixture diagnostics: $details", failure)
            } finally {
                runOnMainSync { cm.removePrimaryClipChangedListener(watcher) }
            }
        } catch (failure: Throwable) {
            finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", failure.stackTraceToString()) })
        } finally {
            activity?.let { a -> runOnMainSync { a.finish() } }
        }
    }

    private fun waitFor(description: String, check: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000L
        do {
            var ok = false
            runOnMainSync { ok = check() }
            if (ok) return
            SystemClock.sleep(40)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Timed out: $description")
    }

    private fun tap(activity: CaptionFixtureActivity, button: Button) {
        val automation = checkNotNull(
            getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        )
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        var previous: Pair<Int, Rect>? = null
        var stable = 0
        var candidate: Pair<Int, Rect>? = null
        var windowCount = 0
        val deadline = SystemClock.uptimeMillis() + 8_000L
        while (SystemClock.uptimeMillis() < deadline) {
            var onScreen: Rect? = null
            runOnMainSync {
                val visible = Rect()
                val rootOffset = Point()
                val location = IntArray(2)
                val insets = activity.window.decorView.rootWindowInsets
                if (activity.one.hasFocus() && button.isAttachedToWindow && button.isShown &&
                    insets?.isVisible(WindowInsets.Type.ime()) == true &&
                    button.text.toString() == "B: 검증 문장 12" &&
                    button.getGlobalVisibleRect(visible, rootOffset) && !visible.isEmpty
                ) {
                    button.getLocationOnScreen(location)
                    visible.offset(location[0] - rootOffset.x, location[1] - rootOffset.y)
                    onScreen = visible
                }
            }
            val windows = automation.windows.orEmpty().filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            windowCount = windows.size
            val buttonRect = onScreen
            val match = if (buttonRect == null) null else windows.mapNotNull { window ->
                val overlap = Rect()
                window.getBoundsInScreen(overlap)
                if (overlap.intersect(buttonRect) && overlap.width() >= 8 && overlap.height() >= 8) {
                    window.id to overlap
                } else null
            }.singleOrNull()
            stable = if (match != null && match == previous) stable + 1 else if (match != null) 1 else 0
            previous = match
            if (stable >= 4) { candidate = match; break }
            SystemClock.sleep(75)
        }
        val target = checkNotNull(candidate) {
            "Native fixture button never stabilized inside one TYPE_INPUT_METHOD window: " +
                "imeWindows=$windowCount stableSamples=$stable previous=$previous"
        }
        val x = target.second.exactCenterX()
        val y = target.second.exactCenterY()
        android.util.Log.i("CaptionFixture", "stable native IME window=${target.first} tap=($x,$y) bounds=${target.second}")
        val now = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                check(automation.injectInputEvent(event, true)) {
                    "UiAutomation refused native event=$action window=${target.first} bounds=${target.second}"
                }
            } finally { event.recycle() }
            if (action == MotionEvent.ACTION_DOWN) SystemClock.sleep(75)
        }
    }
}
