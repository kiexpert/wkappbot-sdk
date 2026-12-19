package kr.kivilab.appbot

import android.content.Context
import android.os.SystemClock
import android.graphics.Rect
import android.view.View
import android.view.ViewTreeObserver
import android.widget.TextView
import android.widget.LinearLayout
import android.widget.HorizontalScrollView

/** Read-only renderer draft. Install only after the external private-surface defense is verified. */
internal class CaptionImeReadOnlyBadge(
    context: Context,
    private val livePrivateEditor: () -> CaptionImeLatestFeed.EditorLease?,
    private val timing: (revision: Long, committedNs: Long, visiblePreDrawNs: Long) -> Unit,
) : CaptionImeLatestFeed.Receiver {
    private val chips = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutDirection = View.LAYOUT_DIRECTION_LTR
    }
    val panel = HorizontalScrollView(context).apply {
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        isFocusable = false
        addView(chips)
    }
    private var displayed: CaptionImeLatestFeed.Batch? = null
    private var measured: CaptionImeLatestFeed.Batch? = null
    private var pendingDraw: ViewTreeObserver.OnPreDrawListener? = null

    override fun currentEditor(): CaptionImeLatestFeed.EditorLease? =
        livePrivateEditor()?.takeIf { panel.isAttachedToWindow && panel.isShown }

    override fun present(batch: CaptionImeLatestFeed.Batch?) {
        if (displayed === batch) return
        clearMeasurement()
        displayed = batch
        chips.removeAllViews()
        if (batch == null || batch.newestFirst.isEmpty()) return
        for (row in batch.newestFirst) {
            chips.addView(TextView(panel.context).apply {
                text = row.label
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                isClickable = false
                isLongClickable = false
                isFocusable = false
            })
        }
        panel.scrollTo(0, 0)
        panel.post { if (displayed === batch) panel.scrollTo(0, 0) }
        pendingDraw = ViewTreeObserver.OnPreDrawListener {
            val first = chips.getChildAt(0)
            if (displayed === batch && measured !== batch && currentEditor() != null &&
                first?.getGlobalVisibleRect(Rect()) == true
            ) {
                measured = batch
                clearMeasurement()
                val now = SystemClock.elapsedRealtimeNanos()
                if (now >= batch.durableCommitNs) timing(batch.revision, batch.durableCommitNs, now)
            }
            true
        }.also { panel.viewTreeObserver.addOnPreDrawListener(it) }
    }

    private fun clearMeasurement() {
        pendingDraw?.let { if (panel.viewTreeObserver.isAlive) panel.viewTreeObserver.removeOnPreDrawListener(it) }
        pendingDraw = null
    }
}
