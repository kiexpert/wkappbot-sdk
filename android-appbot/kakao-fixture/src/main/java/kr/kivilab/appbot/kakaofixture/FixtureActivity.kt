package kr.kivilab.appbot.kakaofixture

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/**
 * Stand-in for KakaoTalk screens. `--es screen rooms` shows a chat list (title, last message, time per row),
 * `--es screen chat` shows an open chat (one message per row). Both are long scrolling lists so the tools can scroll.
 */
class FixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getStringExtra("screen") == "skip-ad-foreground") {
            showSkipAdForeground()
            return
        }
        if (intent.getStringExtra("screen") == "exact-tree") {
            setContentView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(EditText(context).apply {
                    setText("SYNTHETIC_EDITOR_VALUE")
                    contentDescription = "SYNTHETIC_EDITOR_DESCRIPTION"
                })
                addView(EditText(context).apply {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    setText("SYNTHETIC_PASSWORD_VALUE")
                })
                addView(TextView(context).apply {
                    text = "SYNTHETIC_HIDDEN_VALUE"
                    visibility = View.GONE
                })
            })
            return
        }
        val passiveArchive = intent.getStringExtra("screen") == "archive-chat"
        val chat = passiveArchive || intent.getStringExtra("screen") == "chat"
        val list = ListView(this)
        list.adapter = object : BaseAdapter() {
            override fun getCount() = if (chat) 60 else 40
            override fun getItem(position: Int) = position
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val n = position + 1
                fun label(text: String) = TextView(this@FixtureActivity).apply { this.text = text; textSize = 16f; setPadding(24, 8, 24, 8) }
                return LinearLayout(this@FixtureActivity).apply {
                    orientation = if (chat) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                    gravity = Gravity.START
                    if (passiveArchive) {
                        orientation = LinearLayout.VERTICAL
                        addView(label("Archive fixture sender").apply { id = R.id.archive_sender_name })
                        addView(label("Archive fixture message $n").apply { id = R.id.archive_message_text })
                    } else if (chat) addView(label("message $n")) else {
                        addView(label("Fixture room $n"))
                        addView(label("last message $n"))
                        addView(label("12:%02d".format(n % 60)))
                    }
                }
            }
        }
        if (chat) list.isStackFromBottom = true
        if (passiveArchive) {
            setContentView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(EditText(context).apply { setText("Archive fixture draft, never store") })
            })
        } else setContentView(list)
    }

    private var skipAdRoot: LinearLayout? = null
    private var skipAdGeneration = 0

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getStringExtra("screen") == "skip-ad-foreground") showSkipAdForeground()
    }

    /** Reuse one foreground fixture window across trials; do not test a process restart each time. */
    private fun showSkipAdForeground() {
        val run = intent.getStringExtra("run")?.takeIf { it.matches(Regex("[0-9a-f]{32}")) } ?: return
        val root = skipAdRoot ?: LinearLayout(this).also { skipAdRoot = it; setContentView(it) }
        val generation = ++skipAdGeneration
        root.removeAllViews()
        root.postDelayed({
            if (isFinishing || !hasWindowFocus() || generation != skipAdGeneration) return@postDelayed
            val button = android.widget.Button(this).apply { text = "Skip Ad" }
            val shownAt = android.os.SystemClock.elapsedRealtime()
            button.setOnClickListener {
                if (!hasWindowFocus() || generation != skipAdGeneration) return@setOnClickListener
                val elapsed = android.os.SystemClock.elapsedRealtime() - shownAt
                root.removeView(button)
                android.util.Log.i("AppBotSkipFixture", "clicked run=$run elapsedMs=$elapsed")
            }
            root.addView(button)
            android.util.Log.i("AppBotSkipFixture", "inserted run=$run")
            root.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    root.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
                    if (generation == skipAdGeneration && button.isShown && hasWindowFocus()) {
                        val layoutMs = android.os.SystemClock.elapsedRealtime() - shownAt
                        android.util.Log.i("AppBotSkipFixture", "laid_out run=$run layoutMs=$layoutMs")
                        // Signal the first available layout rather than depending on window/process startup.
                        button.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                    }
                    return true
                }
            })
        }, 1600)
    }
}
