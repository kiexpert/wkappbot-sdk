package kr.kivilab.appbot

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout

/**
 * Debug-only fixture for the clipboard / selection tools: two plain inputs (clip-a, clip-b) and a password
 * input (clip-pw), so CI can prove a11y_select, a11y_copy, a11y_cut and a11y_paste move text between fields
 * and report what Android does with a password input. Never present in a release build.
 */
class DebugClipboardFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fun field(desc: String, password: Boolean = false) = EditText(this).apply {
            contentDescription = desc
            hint = desc
            textSize = 18f
            setPadding(24, 24, 24, 24)
            if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(field("clip-a"))
            addView(field("clip-b"))
            addView(field("clip-pw", password = true))
        })
    }
}
