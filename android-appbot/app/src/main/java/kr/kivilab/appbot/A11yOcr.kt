package kr.kivilab.appbot

import android.graphics.Bitmap
import android.os.Build
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * a11y_ocr: the rung below the accessibility tree. A window that draws its own pixels (a game, a video, a canvas) has no nodes to read, so the screen is
 * captured and its text recognised with ML Kit's bundled models. Everything runs on the phone: the models ship inside the APK (no download, no Play
 * Services dependency for the model), and the screenshot is never sent anywhere or stored; the recognised text is returned only to the client that called the tool (which may be a remote AI through the gateway) and is not stored.
 */
object A11yOcr {
    /** Longest edge handed to the recogniser: sharper than a11y_screenshot's 1280 (small text), bounded so a big display does not exhaust memory. */
    private const val MAX_EDGE = 2400
    private const val WAIT_SECONDS = 20L

    fun run(svc: AppBotA11yService, a: JSONObject): String {
        fun fail(code: String, msg: String) = A11yLlmTools.err(code, msg).toString()
        if (Build.VERSION.SDK_INT < 30) return fail("unsupported", "a11y_ocr needs Android 11 (API 30) or newer; this device runs API ${Build.VERSION.SDK_INT}.")
        val lang = a.optString("lang", "korean").lowercase()
        if (lang != "korean" && lang != "latin") return fail("bad_argument", "lang must be korean (reads Korean and Latin) or latin.")
        val target = A11yLlmTools.captureTarget(svc, a)
        if (target.error != null) return target.error.toString()
        val cap = A11yLlmTools.capture(svc, target.display, target.crop)
        val shot = cap.bitmap ?: return A11yLlmTools.captureFailure(cap).toString()
        var scaled: Bitmap? = null
        try {
            val longEdge = maxOf(shot.width, shot.height)
            val scale = if (longEdge > MAX_EDGE) MAX_EDGE.toFloat() / longEdge else 1f
            scaled = if (scale < 1f) Bitmap.createScaledBitmap(shot, maxOf(1, (shot.width * scale).toInt()), maxOf(1, (shot.height * scale).toInt()), true) else shot
            val recognizer = if (lang == "korean") TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                else TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            try {
                val text = Tasks.await(recognizer.process(InputImage.fromBitmap(scaled, 0)), WAIT_SECONDS, TimeUnit.SECONDS)
                val lines = text.textBlocks.flatMap { it.lines }.mapNotNull { l ->
                    val b = l.boundingBox ?: return@mapNotNull null
                    OcrLayout.toScreen(OcrLayout.Line(l.text, b.left, b.top, b.right, b.bottom), scale, cap.cropUsed[0], cap.cropUsed[1])
                }
                return OcrLayout.json(lines, lang, shot.width, shot.height).toString()
            } finally { recognizer.close() }
        } catch (e: java.util.concurrent.TimeoutException) {
            return fail("timeout", "The on-device recogniser did not answer within ${WAIT_SECONDS} s.")
        } catch (e: Exception) {
            return fail("ocr_failed", e.javaClass.simpleName + ": " + (e.message ?: ""))
        } finally {
            if (scaled != null && scaled !== shot) scaled.recycle()
            shot.recycle()
        }
    }
}
