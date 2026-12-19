package kr.kivilab.appbot

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.app.KeyguardManager
import android.inputmethodservice.InputMethodService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.graphics.Rect
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

private object SyntheticCaptionExchange {
    private val main = Handler(Looper.getMainLooper())
    val feed = CaptionImeLatestFeed({ run -> check(main.post(run)) }, { Looper.myLooper() === Looper.getMainLooper() })
    val observedNs = mutableMapOf<Long, Long>() // main thread only, no content
}

/** Dedicated native memo, not the production AppBot Activity and not a real messaging app. */
class CaptionTransportMemoActivity : Activity() {
    lateinit var normal: EditText
    lateinit var protected: EditText
    var edits = 0
        private set
    var sends = 0
        private set

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        fun field(label: String, kind: Int) = EditText(this).apply {
            id = View.generateViewId()
            hint = label
            inputType = kind
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, _, _ -> sends++; true }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { edits++ }
                override fun afterTextChanged(s: Editable?) = Unit
            })
            panel.addView(this)
        }
        normal = field("Synthetic foreground memo", InputType.TYPE_CLASS_TEXT)
        protected = field("Synthetic password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        setContentView(panel)
        panel.requestFocus()
    }

    fun focus(editor: EditText) {
        check(hasWindowFocus())
        editor.requestFocus()
        editor.post {
            if (editor.hasFocus() && editor.hasWindowFocus()) {
                getSystemService(InputMethodManager::class.java).showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
                if (android.os.Build.VERSION.SDK_INT >= 30) editor.windowInsetsController?.show(WindowInsets.Type.ime())
            }
        }
    }
}

/** Test-only bridge. No editor writes, binding only to this debug application's controlled memo. */
class CaptionTransportFixtureIme : InputMethodService() {
    companion object { var instance: CaptionTransportFixtureIme? = null; private set }
    private var generation = 0L
    private var counter = 0L
    private var subscriber: CaptionImeLatestFeed.Subscriber? = null
    private var badge: CaptionImeReadOnlyBadge? = null

    override fun onCreate() { super.onCreate(); instance = this }
    override fun onDestroy() { detach(); instance = null; super.onDestroy() }
    override fun onEvaluateInputViewShown() = true
    override fun onEvaluateFullscreenMode() = false
    override fun onCreateInputView(): View {
        window?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val view = CaptionImeReadOnlyBadge(this, ::verifiedEditor) { revision, committed, drawn ->
            SyntheticCaptionExchange.observedNs.putIfAbsent(revision, drawn - committed)
        }
        badge = view
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Only the transcript row's internal physical ordering is LTR.
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(TextView(this@CaptionTransportFixtureIme).apply { text = "Synthetic keyboard fixture" })
            addView(view.panel, LinearLayout.LayoutParams(-1, -2))
        }
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        detach()
        generation++
    }
    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        val view = badge ?: return
        val thisView = ++counter
        fun attachWhenVisible(attempts: Int) {
            if (counter != thisView) return
            val lease = verifiedEditor()
            if (lease != null && view.panel.isShown && view.panel.isAttachedToWindow) {
                if (subscriber == null) subscriber = SyntheticCaptionExchange.feed.attach(lease, view)
            } else if (attempts > 0) view.panel.postDelayed({ attachWhenVisible(attempts - 1) }, 30)
        }
        view.panel.post { attachWhenVisible(100) }
    }
    override fun onFinishInputView(finishingInput: Boolean) { detach(); super.onFinishInputView(finishingInput) }
    override fun onFinishInput() { detach(); generation++; super.onFinishInput() }
    private fun detach() {
        counter++
        subscriber?.let { SyntheticCaptionExchange.feed.detach(it) }
        subscriber = null
        badge?.present(null)
    }

    private fun verifiedEditor(): CaptionImeLatestFeed.EditorLease? {
        val info = currentInputEditorInfo ?: return null
        val ic = currentInputConnection ?: return null
        val plain = info.inputType and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION) == InputType.TYPE_CLASS_TEXT
        if (generation <= 0 || packageName != "kr.kivilab.appbot.debug" ||
            info.packageName != packageName || !plain || !isInputViewShown ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0) return null
        return CaptionImeLatestFeed.EditorLease(generation, ic)
    }

    internal fun displays(expected: List<String>): Boolean {
        val panel = badge?.panel ?: return expected.isEmpty()
        val chips = panel.getChildAt(0) as? LinearLayout ?: return expected.isEmpty()
        if (chips.childCount != expected.size) return false
        if (expected.isEmpty()) return true
        if (chips.layoutDirection != View.LAYOUT_DIRECTION_LTR || panel.scrollX != 0 ||
            (panel.parent as? LinearLayout)?.layoutDirection != View.LAYOUT_DIRECTION_RTL) return false
        val first = chips.getChildAt(0)
        if (!first.getGlobalVisibleRect(Rect())) return false
        if (expected.size >= 2) {
            val a = IntArray(2)
            val b = IntArray(2)
            first.getLocationOnScreen(a)
            chips.getChildAt(1).getLocationOnScreen(b)
            if (a[0] >= b[0]) return false
        }
        return (0 until chips.childCount).all { i ->
            val row = chips.getChildAt(i) as TextView
            row.text.toString() == expected[i] && !row.isClickable && !row.isLongClickable
        }
    }
}

/** One source-only publisher boundary. No editor or Activity references. */
private object SyntheticCommitWorker {
    fun offer(source: CaptionImeLatestFeed.Source, sequence: Long, count: Int): Boolean {
        val rows = (0 until count).map { i ->
            val rank = count - i
            CaptionImeLatestFeed.Row(1, sequence * 100 + rank, if (i == 0) sequence else null, "S$sequence-$rank")
        }
        return SyntheticCaptionExchange.feed.offer(source,
            CaptionImeLatestFeed.Batch(sequence, SystemClock.elapsedRealtimeNanos(), rows))
    }
}

class CaptionTransportCanaryInstrumentation : Instrumentation() {
    private var enabled = false
    override fun onCreate(args: Bundle?) {
        super.onCreate(args)
        enabled = args?.getString("mode") == "synthetic-caption-transport-only"
        start()
    }
    override fun onStart() {
        val result = runCatching {
            check(enabled) { "Explicit synthetic transport opt-in required" }
            check(android.os.Build.SUPPORTED_ABIS.first() == "x86_64" && android.os.Build.VERSION.SDK_INT == 34)
            val worker = Executors.newSingleThreadExecutor()
            val events = mutableListOf<String>()
            val app = targetContext.applicationContext as Application
            val callback = object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) { events.add(activity.javaClass.name) }
                override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
                override fun onActivityStarted(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivityStopped(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            }
            var memo: CaptionTransportMemoActivity? = null
            runOnMainSync { app.registerActivityLifecycleCallbacks(callback) }
            try {
                val a = startActivitySync(android.content.Intent(targetContext, CaptionTransportMemoActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as CaptionTransportMemoActivity
                memo = a
                waitFor("synthetic memo focus") { a.hasWindowFocus() }
                runOnMainSync { a.focus(a.normal) }
                waitFor("selected native IME window with normal editor") {
                    a.hasWindowFocus() && a.normal.hasFocus() &&
                        a.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true &&
                        CaptionTransportFixtureIme.instance != null
                }
                var publisher: CaptionImeLatestFeed.Source? = null
                runOnMainSync { publisher = SyntheticCaptionExchange.feed.openSource() }
                val token = checkNotNull(publisher)
                fun submit(seq: Long, count: Int): Boolean =
                    worker.submit<Boolean> { SyntheticCommitWorker.offer(token, seq, count) }.get(2, TimeUnit.SECONDS)
                fun expected(seq: Long) = (9 downTo 1).map { "S$seq-$it" }
                for (i in 1L..35L) {
                    check(submit(i, 9))
                    waitFor("memo receives exact visible newest nine, synthetic revision $i") {
                        a.hasWindowFocus() && a.normal.hasFocus() &&
                            CaptionTransportFixtureIme.instance?.displays(expected(i)) == true &&
                            SyntheticCaptionExchange.observedNs.containsKey(i) && a.edits == 0 && a.sends == 0
                    }
                    SystemClock.sleep(60)
                }
                check(!submit(34, 9)) // stale revision
                check(!submit(36, 10)) // out of scope; only <= nine
                waitFor("stale and overlimit do not affect UI") { CaptionTransportFixtureIme.instance?.displays(expected(35)) == true }
                runOnMainSync { a.focus(a.protected) }
                waitFor("protected input has no visible caption") {
                    a.protected.hasFocus() && CaptionTransportFixtureIme.instance?.displays(emptyList()) == true
                }
                check(submit(36, 9))
                waitFor("publication does not leak into protected input") {
                    a.protected.hasFocus() && CaptionTransportFixtureIme.instance?.displays(emptyList()) == true &&
                        !SyntheticCaptionExchange.observedNs.containsKey(36)
                }
                runOnMainSync { a.focus(a.normal) }
                waitFor("distinct new normal editor epoch consumes latest safely") {
                    a.normal.hasFocus() && CaptionTransportFixtureIme.instance?.displays(expected(36)) == true
                }
                runOnMainSync { check(SyntheticCaptionExchange.feed.closeSource(token)) }
                check(!submit(37, 9))
                waitFor("revoked feed clear; no editor/application side effects") {
                    a.normal.hasFocus() && CaptionTransportFixtureIme.instance?.displays(emptyList()) == true &&
                        a.sends == 0 && a.edits == 0 && a.normal.text.isEmpty() && a.protected.text.isEmpty() &&
                        events.isNotEmpty() && events.all { it == CaptionTransportMemoActivity::class.java.name }
                }
                var timings: List<Long> = emptyList()
                runOnMainSync { timings = (6L..35L).map { checkNotNull(SyntheticCaptionExchange.observedNs[it]) }.sorted() }
                val p50 = timings[ceil(.5 * timings.size).toInt() - 1] / 1_000_000.0
                val p95 = timings[ceil(.95 * timings.size).toInt() - 1] / 1_000_000.0
                Bundle().apply {
                    putString("stream", "Synthetic foreground memo received visible caption badges without AppBot Activity.")
                    putString("timing", "synthetic-publish-to-visible-predraw-only n=${timings.size} warmup=5 p50ms=$p50 p95ms=$p95")
                }
            } finally {
                worker.shutdownNow()
                runOnMainSync { app.unregisterActivityLifecycleCallbacks(callback); memo?.finish() }
            }
        }
        result.fold(
            { finish(Activity.RESULT_OK, it) },
            { e -> finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", e.stackTraceToString()) }) },
        )
    }

    private fun waitFor(label: String, test: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8_000
        do {
            var valid = false
            runOnMainSync { valid = test() }
            if (valid) return
            SystemClock.sleep(40)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Timed out: $label")
    }
}
