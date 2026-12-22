package kr.kivilab.appbot.ui

import android.content.Context
import java.net.URI

/**
 * One app-owned offline configuration; the user never chooses/imports model files.
 * Multilingual Whisper small Q5_1 is the balanced Korean/English experimental default;
 * actual Fold5 latency and recognition quality still need device validation.
 */
internal object DictationCanaryModels {
    val asr = OfflineWhisperSession.Model(190_085_487, "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb")
    val vad = OfflineWhisperSession.Model(885_098, "2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987")
    val asrSource = URI("https://huggingface.co/ggerganov/whisper.cpp/resolve/fb5ed9369c26eaf08392504d8446da431e0fffb9/ggml-small-q5_1.bin")
    val vadSource = URI("https://huggingface.co/ggml-org/whisper-vad/resolve/9ffd54a1e1ee413ddf265af9913beaf518d1639b/ggml-silero-v6.2.0.bin")
    val downloadMegabytes: Long get() = (asr.size + vad.size + 999_999) / 1_000_000

    suspend fun prepareInstalled(context: Context): Boolean = DictationModelDownload.prepare(context)
}
