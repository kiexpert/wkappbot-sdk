package kr.kivilab.appbot

import android.app.Activity
import android.app.Instrumentation
import android.os.Build
import android.os.Bundle
import android.os.Process
import kotlin.math.abs

/** Debug-only Android JNI smoke test. No audio device, filesystem audio, external profile or IPC. */
class SileroVadCanaryInstrumentation : Instrumentation() {
    private var optedIn = false
    private var expectedAbi = ""

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        optedIn = arguments?.getString("mode") == "silero-synthetic-canary-only"
        expectedAbi = arguments?.getString("expectedAbi").orEmpty()
        start()
    }

    override fun onStart() {
        val result = runCatching {
            check(optedIn) { "Explicit synthetic-canary opt-in required" }
            check(expectedAbi in setOf("x86_64", "arm64-v8a")) { "Specify exact expected ABI" }
            val abi = Build.SUPPORTED_ABIS.first()
            val arch = System.getProperty("os.arch").orEmpty()
            val expectedArch = if (expectedAbi == "x86_64") setOf("x86_64", "amd64") else setOf("aarch64", "arm64")
            check(abi == expectedAbi && arch in expectedArch && Process.is64Bit()) {
                "Unexpected Android process ABI/device primary ABI: $arch/$abi"
            }
            val model = targetContext.assets.open("silero_canary/v6.3/silero_vad.onnx").use { it.readBytes() }
            val wrong = model.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
            check(runCatching { SileroVadOrt.fromBundledAsset(wrong).close() }
                .exceptionOrNull() is IllegalArgumentException) { "Off-digest model did not fail closed" }
            val reference = listOf(.010819703f, .013651669f, .012059987f, .013015121f)
            val got = SileroVadOrt.fromBundledAsset(model).use { detector ->
                val silence = FloatArray(512)
                val observed = List(reference.size) { detector.probability(silence) }
                check(reference.zip(observed).all { (expect, actual) ->
                    actual.isFinite() && abs(expect - actual) <= .001f
                }) { "Android JNI probabilities disagree with fixed CPU reference" }
                detector.reset()
                check(abs(detector.probability(silence) - reference.first()) <= .001f) { "Model state was not reset" }
                observed
            }

            SileroVadEpoch(SileroVadOrt.fromBundledAsset(model)).use { vad ->
                vad.beginEpoch(1, 4800)
                val silence = ShortArray(320)
                val quiet = ShortArray(320) { ((it * 37 and 255) - 128).toShort() }
                check(vad.accept(1, 4800, silence).isEmpty())
                check(vad.accept(1, 5120, quiet).isEmpty())
                check(vad.accept(1, 5440, silence).isEmpty())
                check(runCatching { vad.accept(1, 5761, silence) }.isFailure) { "Dropped sample must fail closed" }
                check(vad.accept(1, 5760, silence).isEmpty()) // Gapped epoch was retired.
                vad.beginEpoch(2, 10000)
                vad.endEpoch(1)
                check(vad.accept(1, 5760, silence).isEmpty()) // Old callback cannot enter epoch two.
                check(vad.accept(2, 10000, silence).isEmpty())
                vad.endEpoch(2)
                check(vad.accept(2, 10320, silence).isEmpty()) // No late endpoint after stop.
                vad.beginEpoch(3, 0)
                check(vad.accept(3, 0, silence).isEmpty())
                check(vad.accept(3, 320, silence).isEmpty())
            }
            Bundle().apply {
                putString("stream", "Silero VAD Android JNI synthetic canary passed.")
                putString("proof", "abi=$abi arch=$arch sdk=${Build.VERSION.SDK_INT}" +
                    " ort=${ai.onnxruntime.OrtEnvironment.getEnvironment().version}" +
                    " modelSha=${SileroVadOrt.MODEL_SHA256} silence=$got")
            }
        }
        result.fold(
            onSuccess = { finish(Activity.RESULT_OK, it) },
            onFailure = { failure ->
                finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", failure.stackTraceToString()) })
            },
        )
    }
}
