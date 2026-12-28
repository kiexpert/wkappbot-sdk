package kr.kivilab.appbot

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.View

/**
 * Debug-only fixture for the empty-tree reason: a full-screen window that draws its own pixels and exposes no accessibility nodes (what a game or a video
 * surface looks like to a11y_snapshot), so CI can prove the answer says why the tree is empty. Never present in a release build.
 */
class DebugCanvasFixtureActivity : Activity() {
    private class Pixels(ctx: Context) : View(ctx) {
        private val paint = Paint().apply { color = Color.RED; textSize = 96f }
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
        override fun onDraw(c: Canvas) { c.drawColor(Color.rgb(20, 20, 60)); c.drawText("drawn, not a node", 40f, 300f, paint) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(Pixels(this))
    }
}
