package kr.kivilab.appbot

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT
import android.widget.EditText
import android.widget.LinearLayout

/** Test-only fields: no real app, network, or message submission. */
class DebugNodeWriteFixtureActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            fun field(desc: String, value: String, actionResult: Boolean? = null) {
                addView(object : EditText(this@DebugNodeWriteFixtureActivity) {
                    override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean {
                        if (action == ACTION_SET_TEXT && actionResult != null) return actionResult
                        return super.performAccessibilityAction(action, args)
                    }
                }.apply {
                    contentDescription = desc
                    showSoftInputOnFocus = false
                    setSingleLine(true)
                    setText(value)
                }, MATCH_PARENT, WRAP_CONTENT)
            }
            field("QA unique editor", "seed unique")
            field("QA duplicate editor", "seed duplicate A")
            field("QA duplicate editor", "seed duplicate B")
            field("QA rejecting editor", "seed rejecting", false)
            field("QA ignoring editor", "seed ignoring", true)
            requestFocus()
        })
    }
}
