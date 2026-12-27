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
    /** Streaming Korean zipformer (Apache-2.0 model card) for the live word row: encoder, decoder, joiner, tokens. Optional. */
    private const val STREAM = "https://huggingface.co/k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16/resolve/84fd200583460a3adb7f68b8dd6a740359a775ff/"
    val stream: List<Pair<OfflineWhisperSession.Model, URI>> = listOf(
        OfflineWhisperSession.Model(126_968_852, "8d0b1aa24fbedd4e3948564ab7facd151b8ce9b0c48fc987c541de2de3af5697") to
            URI(STREAM + "encoder-epoch-99-avg-1.int8.onnx"),
        OfflineWhisperSession.Model(2_844_692, "68ea197936aabd249f38b53a87c775422bca64428ad4427d0e6e8092593e71fb") to
            URI(STREAM + "decoder-epoch-99-avg-1.int8.onnx"),
        OfflineWhisperSession.Model(2_581_421, "128b80a66a1f718488af8560f9d15895109b99ff3e573f0a0130e03774ef1ced") to
            URI(STREAM + "joiner-epoch-99-avg-1.int8.onnx"),
        OfflineWhisperSession.Model(60_246, "016bdf0965029263b7ad01b742366ee542ef0bef38261510e8176ff6f2e9e668") to
            URI(STREAM + "tokens.txt"),
    )
    /** CAM++ voice embeddings (3D-Speaker, Apache-2.0 model card), to give each voice its own live line. Optional. */
    val speaker: Pair<OfflineWhisperSession.Model, URI> =
        OfflineWhisperSession.Model(28_281_165, "53cab20ba8f2eb2f6e2d89ecc18e88ef3222169b61b4419cbc13666744a4574b") to
            URI("https://huggingface.co/csukuangfj/speaker-embedding-models/resolve/7829dca2f727a909e19d85983779c16db91a8f98/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx")
    /** Everything the live lines use: words, then speakers. The same instances each time: Model compares by identity. */
    val live: List<Pair<OfflineWhisperSession.Model, URI>> = stream + speaker
    val downloadMegabytes: Long get() = (asr.size + vad.size + 999_999) / 1_000_000
    /** Only fetched when the owner taps the button ([DictationStreamDownloadRow]). */
    fun megabytes(models: List<Pair<OfflineWhisperSession.Model, URI>>): Long = (models.sumOf { it.first.size } + 999_999) / 1_000_000

    suspend fun prepareInstalled(context: Context): Boolean = DictationModelDownload.prepare(context)
}
