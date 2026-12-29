package kr.kivilab.appbot

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/** Non-semantic display in a FLAG_SECURE owner window; never an EditText or node value (the clipboard copy is made when the code is issued). */
internal class GitHubVerificationCodeView(context: Context, color: Int) : View(context) {
    private var code: String? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        textSize = 24 * resources.displayMetrics.scaledDensity
    }

    init {
        visibility = GONE
        isSaveEnabled = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            setAccessibilityDataSensitive(ACCESSIBILITY_DATA_SENSITIVE_YES)
        }
    }

    fun setCode(value: String?) {
        code = value
        visibility = if (value == null) GONE else VISIBLE
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val p = paint.fontMetrics
        setMeasuredDimension(resolveSize(paint.measureText(code.orEmpty()).toInt() + 2, widthMeasureSpec),
            resolveSize((p.bottom - p.top).toInt() + 2, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        code?.let { canvas.drawText(it, 0f, -paint.fontMetrics.top, paint) }
    }
}
