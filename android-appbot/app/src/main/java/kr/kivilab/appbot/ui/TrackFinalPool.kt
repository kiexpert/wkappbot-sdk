package kr.kivilab.appbot.ui

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.nio.file.Path

/** Experimental preflight. No production DeviceProof caller. A failed gate
 * returns null before capture starts, selecting the existing one-worker queue.
 * Proof must be measured on the exact model/device/ABI and worker configuration,
 * not inferred from file sizes or from a JVM fake decoder result. */
internal class TrackFinalPool private constructor(
    private val leases: List<IndependentWhisperFinalLease>,
) : AutoCloseable {
    data class DeviceProof(
        val modelSha: String, val fingerprint: String, val abi: String,
        val knownSlots: Int, val unknownSlots: Int,
        val measuredAdditionalPeakBytes: Long,
    )
    fun config(track: (OfflineDictationResults.Utterance) -> Int?) =
        TrackFinalQueue.Config(2,2,track) { slot -> leases[slot] }
    fun cancel() = leases.forEach { it.cancel() }
    override fun close() = leases.forEach { it.close() }

    companion object {
        /** Gate estimates available memory, never a reservation or OOM guarantee. */
        fun open(app: Context, root: Path, model: OfflineWhisperSession.Model,
            authorized: () -> Boolean, proof: DeviceProof): TrackFinalPool? {
            if (!authorized() || proof.modelSha != model.sha256 ||
                proof.fingerprint != Build.FINGERPRINT || proof.abi != Build.SUPPORTED_ABIS.firstOrNull() ||
                proof.knownSlots != 2 || proof.unknownSlots != 2 ||
                proof.measuredAdditionalPeakBytes !in model.size..(16L shl 30)) return null
            val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            if (manager.isLowRamDevice) return null
            val reservation = proof.measuredAdditionalPeakBytes + proof.measuredAdditionalPeakBytes / 2
            fun headroom(): Long {
                val info = ActivityManager.MemoryInfo()
                manager.getMemoryInfo(info)
                return if (info.lowMemory) 0 else (info.availMem - info.threshold).coerceAtLeast(0)
            }
            if (headroom() < reservation) return null
            val opened = ArrayList<IndependentWhisperFinalLease>(4)
            var complete = false
            try {
                repeat(4) {
                    if (!authorized() || headroom() < reservation / 3) return null
                    opened.add(IndependentWhisperFinalLease.open(root,model,authorized) ?: return null)
                }
                if (!authorized() || headroom() < reservation / 3) return null
                complete = true
                return TrackFinalPool(opened.toList())
            } finally { if (!complete) opened.forEach { it.close() } }
        }
    }
}
