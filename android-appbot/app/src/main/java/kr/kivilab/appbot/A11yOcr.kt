package kr.kivilab.appbot

import android.graphics.Bitmap
import android.os.Build
import org.json.JSONObject

/**
 * a11y_ocr: the rung below the accessibility tree. A window that draws its own pixels (a game, a video, a canvas) has no nodes to read, so the screen is
 * captured and its text recognised with ML Kit's bundled models. Everything runs on the phone: the models ship inside the APK (no download, no Play
 * Services dependency for the model), and the screenshot is never sent anywhere or stored; the recognised text is returned only to the client that called the tool (which may be a remote AI through the gateway) and is not stored.
 * The recogniser itself lives in [OnDeviceOcr], shared with media_ocr (image files and MediaStore photos).
 */
object A11yOcr {
    fun run(svc: AppBotA11yService, a: JSONObject): String {
        fun fail(code: String, msg: String) = A11yLlmTools.err(code, msg).toString()
        if (Build.VERSION.SDK_INT < 30) return fail("unsupported", "a11y_ocr needs Android 11 (API 30) or newer; this device runs API ${Build.VERSION.SDK_INT}.")
        val lang = OnDeviceOcr.normalizeLang(a.optString("lang", "korean"))
            ?: return fail("bad_argument", "lang must be korean (reads Korean and Latin) or latin.")
        val target = A11yLlmTools.captureTarget(svc, a)
        if (target.error != null) return target.error.toString()
        val cap = A11yLlmTools.capture(svc, target.display, target.crop)
        val shot = cap.bitmap ?: return A11yLlmTools.captureFailure(cap).toString()
        var scaled: Bitmap? = null
        try {
            val longEdge = maxOf(shot.width, shot.height)
            val scale = if (longEdge > OnDeviceOcr.MAX_EDGE) OnDeviceOcr.MAX_EDGE.toFloat() / longEdge else 1f
            scaled = OnDeviceOcr.scaled(shot)
            val text = OnDeviceOcr.recognize(scaled, lang)
            val lines = OnDeviceOcr.lines(text)
                .map { OcrLayout.toScreen(it, scale, cap.cropUsed[0], cap.cropUsed[1]) }
            return OcrLayout.json(lines, lang, shot.width, shot.height).toString()
        } catch (e: java.util.concurrent.TimeoutException) {
            return fail("timeout", "The on-device recogniser did not answer within ${OnDeviceOcr.WAIT_SECONDS} s.")
        } catch (e: Exception) {
            return fail("ocr_failed", e.javaClass.simpleName + ": " + (e.message ?: ""))
        } finally {
            if (scaled != null && scaled !== shot) scaled.recycle()
            shot.recycle()
        }
    }
}
