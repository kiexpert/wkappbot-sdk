package kr.kivilab.appbot

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * CI-only screens for recorded flows: a form, then a list. Extras change what a replay meets: `delay` (ms) shows the save
 * button late, `gone` leaves it out, `reorder` turns the list around. No real app, network, or message.
 */
class DebugFlowFixtureActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; isFocusableInTouchMode = true }
        fun add(view: android.view.View) = page.addView(view, MATCH_PARENT, WRAP_CONTENT)
        val status = TextView(this).apply { text = "flow fixture ready" }
        fun field(desc: String, type: Int) = EditText(this).apply {
            contentDescription = desc
            showSoftInputOnFocus = false
            inputType = type
        }.also(::add)
        fun button(label: String, press: () -> Unit) = Button(this).apply { text = label; isAllCaps = false; setOnClickListener { press() } }
        add(status)
        val name = field("flow name", InputType.TYPE_CLASS_TEXT)
        field("flow secret", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val saveHolder = LinearLayout(this).also(::add)
        val save = button("저장") { status.text = "saved:${name.text}" }
        if (!intent.getBooleanExtra("gone", false)) {
            Handler(Looper.getMainLooper()).postDelayed({ saveHolder.addView(save, MATCH_PARENT, WRAP_CONTENT) },
                intent.getIntExtra("delay", 0).toLong())
        }
        add(button("삭제") { status.text = "deleted" })
        add(button("→") { status.text = "arrowed" }.apply { id = R.id.btn_send })
        add(button("확인") { status.text = "confirmed" })
        add(button("다음") {
            page.removeAllViews()
            add(status)
            val items = listOf("A", "B", "C").let { if (intent.getBooleanExtra("reorder", false)) it.reversed() else it }
            for (item in items) add(button("항목 $item") { status.text = "picked:$item" })
        })
        setContentView(page)
        page.requestFocus()
    }
}
