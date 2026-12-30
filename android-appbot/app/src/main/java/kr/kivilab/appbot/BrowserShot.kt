package kr.kivilab.appbot

import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The picture of a browser page, on screen or not.
 *
 * A WebView that no window shows stops drawing: once it has been in a window it keeps handing out the last frame it
 * made. So a page that is not on screen is lent, for the moment of the picture, to a window on a private virtual
 * display that nobody sees, and put back where it was. Nothing comes forward on the phone.
 */
internal object BrowserShot {
    private const val W = 1080
    private const val H = 1920
    private const val FRAME_MS = 5_000L
    private const val CANNOT = "the page is not on screen and could not be drawn; show the browser and try again"
    private val main = Handler(Looper.getMainLooper())
    private val one = Any() // one picture at a time: a page can only be lent once

    /** PNG of [page], base64. Never call on the main thread: it waits for the page to draw. */
    fun png(ctx: Context, page: WebView): String = synchronized(one) {
        check(Looper.myLooper() != Looper.getMainLooper()) { CANNOT }
        val lent = onMain<Lent?>(tooLate = { it?.giveBack() }) {
            if (page.isAttachedToWindow && page.windowVisibility == View.VISIBLE && page.isShown) null else Lent(ctx, page)
        }
        try {
            if (lent != null) awaitFrame(page)
            onMain { render(page) }
        } finally {
            if (lent != null) onMain { lent.giveBack() }
        }
    }

    /**
     * [block] on the main thread. A caller that stops waiting leaves its mark: the block then does not start, or, if
     * it was already running, what it made is handed to [tooLate] to be undone.
     */
    private fun <T> onMain(tooLate: (T) -> Unit = {}, block: () -> T): T {
        val out = AtomicReference<Result<T>?>()
        val gone = Result.failure<T>(IllegalStateException(CANNOT))
        val done = CountDownLatch(1)
        main.post {
            if (out.get() == null) {
                val made = runCatching(block)
                if (!out.compareAndSet(null, made)) made.onSuccess(tooLate)
            }
            done.countDown()
        }
        if (!done.await(30, TimeUnit.SECONDS)) out.compareAndSet(null, gone)
        return checkNotNull(out.get()) { CANNOT }.getOrThrow()
    }

    /** Waits until what the page holds now, script-painted frames included, is ready to be drawn. */
    private fun awaitFrame(page: WebView) {
        Thread.sleep(400) // the page has just become visible: let its own animation frames run
        val drawn = CountDownLatch(1)
        onMain {
            page.postVisualStateCallback(0, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) = drawn.countDown()
            })
        }
        check(drawn.await(FRAME_MS, TimeUnit.MILLISECONDS)) { CANNOT }
        Thread.sleep(100)
    }

    private fun render(page: WebView): String {
        val bw = if (page.width > 0) page.width else W
        val bh = if (page.height > 0) page.height else H
        val bmp = Bitmap.createBitmap(bw / 2, bh / 2, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.scale(0.5f, 0.5f); page.draw(c)
        // Nothing at all was painted: say so instead of handing out an empty picture.
        check((0 until 8).any { x -> (0 until 8).any { y -> bmp.getPixel(x * bmp.width / 8, y * bmp.height / 8) != 0 } }) { CANNOT }
        val bos = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.PNG, 90, bos)
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    /**
     * [page] in the private window a picture uses, for a load that stopped while it had none. Nothing shows on the
     * owner's screen and the window takes no focus. A screen of the owner's may take the page out at any moment: the
     * loan then ends and [Loan.giveBack] leaves the page where it is. Main thread only.
     */
    fun hold(ctx: Context, page: WebView): Loan = Lent(ctx, page)

    interface Loan {
        val held: Boolean
        fun giveBack()
    }

    /** [page] in a window of its own on a private display, until [giveBack]. Main thread only. */
    private class Lent(ctx: Context, private val page: WebView) : Loan {
        private val width = if (page.width > 0) page.width else W
        private val height = if (page.height > 0) page.height else H
        private val parent = page.parent as? ViewGroup
        private val index = parent?.indexOfChild(page) ?: -1
        private val params = page.layoutParams
        private val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        private var display: VirtualDisplay? = null
        private var window: Presentation? = null
        private var holder: FrameLayout? = null

        init {
            try {
                reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, main)
                val made = ctx.getSystemService(DisplayManager::class.java).createVirtualDisplay(
                    "appbot-browser-shot", width, height, page.resources.displayMetrics.densityDpi, reader.surface, 0)
                display = made
                val shown = Presentation(ctx.applicationContext, made.display)
                window = shown
                shown.window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
                val frame = FrameLayout(shown.context)
                holder = frame
                shown.setContentView(frame)
                shown.show()
                parent?.removeView(page)
                frame.addView(page, FrameLayout.LayoutParams(width, height))
            } catch (e: Exception) {
                giveBack()
                throw IllegalStateException(CANNOT, e)
            }
        }

        override val held: Boolean get() = holder != null && page.parent === holder

        override fun giveBack() {
            // The owner may have opened the browser meanwhile and taken the page: then it is already where it belongs.
            if (page.parent === holder && holder != null) holder?.removeView(page)
            runCatching { window?.dismiss() }
            display?.release()
            reader.close()
            if (page.parent != null) return
            if (parent != null && parent.isAttachedToWindow) parent.addView(page, index.coerceAtMost(parent.childCount), params)
            else page.layout(0, 0, width, height)
        }
    }
}
