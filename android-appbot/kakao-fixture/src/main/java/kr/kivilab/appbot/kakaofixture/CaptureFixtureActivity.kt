package kr.kivilab.appbot.kakaofixture

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout

/**
 * Public fixture of the single-window capture proof: a solid green window. `--es screen password` adds a password field,
 * `--es screen secure` sets FLAG_SECURE.
 */
class CaptureFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val screen = intent.getStringExtra("screen")
        if (screen == "secure") window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.GREEN)
            if (screen == "password") addView(EditText(context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText("SYNTHETIC_PASSWORD_VALUE")
            })
        })
    }
}

/** A solid red window over the middle of [CaptureFixtureActivity], not touch modal, so the window below stays listed. */
class CaptureCoverActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        setContentView(View(this).apply { setBackgroundColor(Color.RED) })
        val screen = resources.displayMetrics
        window.setLayout(screen.widthPixels * 2 / 3, screen.heightPixels / 3)
    }
}
