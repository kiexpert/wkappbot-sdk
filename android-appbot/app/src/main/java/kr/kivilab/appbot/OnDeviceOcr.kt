package kr.kivilab.appbot

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit

/**
 * The bundled on-device ML Kit text recogniser shared by a11y_ocr (screen pixels) and media_ocr (MediaStore photos and image files).
 * The models ship inside the APK (no download, no Play Services dependency for the model): recognition runs on the phone, the input image is never
 * sent anywhere or stored, and the recognised text is returned only to the client that called the tool.
 */
object OnDeviceOcr {
    /** Longest edge handed to the recogniser (see OcrLayout.MAX_EDGE). */
    const val MAX_EDGE = OcrLayout.MAX_EDGE
    const val WAIT_SECONDS = 20L

    /** korean (reads Korean and Latin) or latin; null for anything else. */
    fun normalizeLang(raw: String): String? {
        val lang = raw.lowercase()
        return if (lang == "korean" || lang == "latin") lang else null
    }

    /** Downscales [src] to at most [MAX_EDGE] on its longest side; returns [src] itself when it is already small enough (recycle only a different bitmap). */
    fun scaled(src: Bitmap): Bitmap {
        val longEdge = maxOf(src.width, src.height)
        val scale = if (longEdge > MAX_EDGE) MAX_EDGE.toFloat() / longEdge else 1f
        return if (scale < 1f) Bitmap.createScaledBitmap(src, maxOf(1, (src.width * scale).toInt()), maxOf(1, (src.height * scale).toInt()), true) else src
    }

    /** One recogniser client for [lang]; a batch opens one, runs every image through it and closes it once. */
    fun newRecognizer(lang: String): TextRecognizer =
        if (lang == "korean") TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        else TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    /** Recognises the text in [bitmap] with [recognizer]. Blocking (call from a worker thread like a11y_ocr). */
    fun await(recognizer: TextRecognizer, bitmap: Bitmap): Text =
        Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)), WAIT_SECONDS, TimeUnit.SECONDS)

    /** One call with a recogniser made and closed just for it (a11y_ocr, a single media_ocr image). */
    fun recognize(bitmap: Bitmap, lang: String): Text {
        val recognizer = newRecognizer(lang)
        try {
            return await(recognizer, bitmap)
        } finally { recognizer.close() }
    }

    /** The recognised lines with their pixel boxes and the recogniser's confidence when it reports one. */
    fun lines(text: Text): List<OcrLayout.Line> = text.textBlocks.flatMap { it.lines }.mapNotNull { l ->
        val b = l.boundingBox ?: return@mapNotNull null
        OcrLayout.Line(l.text, b.left, b.top, b.right, b.bottom, l.confidence)
    }
}
