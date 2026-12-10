package kr.kivilab.appbot

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.text.TextWatcher
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Debug-only fixture for IME testing: shows an EditText that refuses a11y_type (via
 * performAccessibilityAction returning false for ACTION_SET_TEXT), so CI can prove the IME
 * route works when a11y_type is blocked. Content description "ime-fixture-field" so the test
 * can find it. Text display below shows what the IME wrote.
 */
class DebugImeFixtureActivity : Activity() {
    private lateinit var editText: EditText
    private lateinit var textDisplay: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        editText = object : EditText(this@DebugImeFixtureActivity) {
            override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
                if (action == android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT) return false
                return super.performAccessibilityAction(action, arguments)
            }
        }.apply {
            contentDescription = "ime-fixture-field"
            hint = "IME will type here"
            textSize = 16f
            setPadding(16, 16, 16, 16)
        }

        textDisplay = TextView(this).apply {
            text = "Text: (empty)"
            textSize = 14f
            setPadding(16, 16, 16, 16)
            setTextColor(Color.DKGRAY)
        }

        editText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                textDisplay.text = "Text: ${editText.text}"
            }

            override fun afterTextChanged(s: android.text.Editable?) {}
        })

        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.WHITE)
                addView(editText)
                addView(textDisplay)
                addView(EditText(this@DebugImeFixtureActivity).apply {
                    hint = "Protected fixture"
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                })
            }
        )
    }
}
