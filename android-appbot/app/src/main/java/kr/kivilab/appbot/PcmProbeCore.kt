package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Android-free core of the on-device PCM probe (`media_pcm_probe`):
 *  1. [PcmResampler16k] — downmix any 1–2 channel stream to mono and resample it in streaming
 *     fashion to 16 kHz, 16-bit PCM chunks (100 ms each).
 *  2. [PcmAggregator] — keeps only aggregate numbers: duration, RMS/energy, 10 ms frame level
 *     statistics, syllable-boundary rhythm, a lightweight theta-PLL rhythm summary and the
 *     Rank15 sketch summary (8-band energy ranking, same band edges and 512-sample / 10 ms hop
 *     arithmetic as `Rank15BandOnset`).
 *
 * No Android imports, no file access, no network access: callers hand PCM in and get numbers out.
 * Nothing here ever retains a file name, path, phone number, speaker name or the audio itself.
 */
internal data class Rank15Summary(
    val frames: Int,
    val codes: Int,
    val distinctCodes: Int,
    val topBandCounts: List<Int>,
    val bandEnergyFractions: List<Double>,
    val analyzedMs: Long,
    val stride: Int,
    val capped: Boolean,
)

/** Numbers only. Every leaf is a number, a boolean or a list of numbers. */
internal data class PcmAggregate(
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val samples: Long,
    val durationMs: Long,
    val rmsDbfs: Double,
    val peakDbfs: Double,
    val meanAbsDbfs: Double,
    val zeroCrossingRate: Double,
    val activeFrameRatio: Double,
    val frames10ms: Int,
    val frameRmsP10Dbfs: Double,
    val frameRmsMedianDbfs: Double,
    val frameRmsP90Dbfs: Double,
    val syllableBoundaries: Int,
    val syllableRateHz: Double,
    val syllableMedianIntervalMs: Double,
    val syllableIntervalCv: Double,
    val thetaRateHz: Double,
    val thetaPeriodMs: Double,
    val thetaLocked: Boolean,
    val thetaLockScore: Double,
    val thetaBoundaries: Int,
    val rank15: Rank15Summary,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("sampleRate", sampleRate)
        .put("channels", channels)
        .put("bitsPerSample", bitsPerSample)
        .put("samples", samples)
        .put("durationMs", durationMs)
        .put("rmsDbfs", round3(rmsDbfs))
        .put("peakDbfs", round3(peakDbfs))
        .put("meanAbsDbfs", round3(meanAbsDbfs))
        .put("zeroCrossingRate", round4(zeroCrossingRate))
        .put("activeFrameRatio", round3(activeFrameRatio))
        .put("frames10ms", frames10ms)
        .put("frameRmsP10Dbfs", round3(frameRmsP10Dbfs))
        .put("frameRmsMedianDbfs", round3(frameRmsMedianDbfs))
        .put("frameRmsP90Dbfs", round3(frameRmsP90Dbfs))
        .put("syllableBoundaries", syllableBoundaries)
        .put("syllableRateHz", round3(syllableRateHz))
        .put("syllableMedianIntervalMs", round3(syllableMedianIntervalMs))
        .put("syllableIntervalCv", round3(syllableIntervalCv))
        .put("thetaRateHz", round3(thetaRateHz))
        .put("thetaPeriodMs", round3(thetaPeriodMs))
        .put("thetaLocked", thetaLocked)
        .put("thetaLockScore", round3(thetaLockScore))
        .put("thetaBoundaries", thetaBoundaries)
        .put("rank15", JSONObject()
            .put("frames", rank15.frames)
            .put("codes", rank15.codes)
            .put("distinctCodes", rank15.distinctCodes)
            .put("topBandCounts", JSONArray(rank15.topBandCounts))
            .put("bandEnergyFractions", JSONArray(rank15.bandEnergyFractions.map { round4(it) }))
            .put("analyzedMs", rank15.analyzedMs)
            .put("stride", rank15.stride)
            .put("capped", rank15.capped))

    private companion object {
        fun round3(x: Double) = Math.round(x * 1000.0) / 1000.0
        fun round4(x: Double) = Math.round(x * 10000.0) / 10000.0
    }
}

/**
 * Streaming downmix + linear-interpolation resampler to 16 kHz mono 16-bit PCM.
 * The resampler keeps at most a handful of source frames in memory (never the whole stream) and
 * hands 100 ms chunks of 16 kHz mono PCM to [sink] (borrowed array: copy if retained).
 */
internal class PcmResampler16k(
    val sourceRate: Int,
    val channels: Int,
    private val sink: (ShortArray, Int) -> Unit,
) {
    init {
        require(sourceRate in PcmProbePolicy.MIN_SOURCE_RATE..PcmProbePolicy.MAX_SOURCE_RATE) { "sourceRate out of range" }
        require(channels in 1..PcmProbePolicy.MAX_CHANNELS) { "channels out of range" }
    }

    private val step = sourceRate.toDouble() / TARGET_RATE
    private var buf = DoubleArray(4096)
    private var len = 0
    private var base = 0L
    private var nextPos = 0.0
    private val out = ShortArray(CHUNK_SAMPLES)
    private var outLen = 0
    private val frame = DoubleArray(channels)
    private var frameFill = 0

    /** Total 16 kHz mono samples produced so far. */
    var produced: Long = 0L
        private set

    /** Feed interleaved 16-bit PCM ([count] samples, a whole number of frames). */
    fun feed(samples: ShortArray, count: Int) {
        val n = minOf(count, samples.size)
        var i = 0
        while (i < n) {
            frame[frameFill++] = samples[i++].toDouble()
            if (frameFill == channels) {
                frameFill = 0
                var sum = 0.0
                for (c in 0 until channels) sum += frame[c]
                pushMono(sum / channels)
            }
        }
        drain(flush = false)
    }

    /** End of stream: flush the last interpolated sample(s) and the trailing chunk. */
    fun finish() {
        frameFill = 0
        drain(flush = true)
        if (outLen > 0) {
            sink(out, outLen)
            outLen = 0
        }
    }

    private fun pushMono(v: Double) {
        if (len == buf.size) {
            compact()
            if (len == buf.size) buf = buf.copyOf(buf.size * 2)
        }
        buf[len++] = v
    }

    private fun compact() {
        val drop = (floor(nextPos).toLong() - base).coerceAtLeast(0L).coerceAtMost(len.toLong()).toInt()
        if (drop <= 0) return
        System.arraycopy(buf, drop, buf, 0, len - drop)
        len -= drop
        base += drop
    }

    private fun drain(flush: Boolean) {
        while (true) {
            val idx = floor(nextPos).toLong()
            val i = (idx - base).toInt()
            if (i < 0 || i >= len) break
            val v = if (i + 1 < len) {
                val frac = nextPos - idx
                buf[i] * (1.0 - frac) + buf[i + 1] * frac
            } else if (flush) {
                buf[i]
            } else break
            out[outLen++] = toPcm16(v)
            produced++
            nextPos += step
            if (outLen == out.size) {
                sink(out, outLen)
                outLen = 0
            }
        }
        compact()
    }

    companion object {
        const val TARGET_RATE = 16000
        const val CHUNK_SAMPLES = 1600 // 100 ms at 16 kHz

        fun toPcm16(v: Double): Short = Math.round(v).toInt().coerceIn(-32768, 32767).toShort()
    }
}

/**
 * Aggregate-only statistics over 16 kHz mono 16-bit PCM. Keeps scalar totals and at most two hours
 * of 10 ms frame levels; never stores the audio. Feed [feed] then call [finish] once.
 */
internal class PcmAggregator(
    private val rank15Stride: Int = 1,
    private val maxRank15Frames: Int = 60_000,
    private val maxFrames10ms: Int = 720_000,
) {
    private var totalSamples = 0L
    private var sumSquares = 0.0
    private var sumAbs = 0.0
    private var peakAbs = 0
    private var zeroCrossings = 0L
    private var lastSign = 0

    // 10 ms frame levels (short units, sqrt of mean square)
    private var frame10SumSq = 0.0
    private var frame10Pos = 0
    private var frame10Levels = DoubleArray(1024)
    private var frame10Count = 0

    // 20 ms frames for the theta-PLL summary
    private var frame20SumSq = 0.0
    private var frame20SumDiffSq = 0.0
    private var frame20Prev = 0.0
    private var frame20Crossings = 0
    private var frame20LastSign = 0
    private var frame20Pos = 0
    private val theta = ThetaPll()

    // Rank15 sketch over the last 512 samples (hop 160)
    private val ring = ShortArray(RANK15_N)
    private var ringPos = 0
    private var hopCount = 0
    private var hopFrames = 0L
    private var r15Frames = 0
    private var r15Codes = 0
    private var r15Capped = false
    private val r15Seen = BooleanArray(32768)
    private var r15Distinct = 0
    private val r15TopBand = IntArray(BANDS)
    private val r15BandSum = DoubleArray(BANDS)
    private val re = DoubleArray(RANK15_N)
    private val im = DoubleArray(RANK15_N)
    private val bandEnergy = DoubleArray(BANDS)

    private var finished = false

    fun feed(samples: ShortArray, count: Int) {
        check(!finished) { "aggregator already finished" }
        val n = minOf(count, samples.size)
        for (k in 0 until n) {
            val s = samples[k]
            val d = s.toDouble()
            totalSamples++
            sumSquares += d * d
            sumAbs += abs(d)
            val a = if (s < 0) -s.toInt() else s.toInt()
            if (a > peakAbs) peakAbs = a
            val sign = when {
                s > 0 -> 1
                s < 0 -> -1
                else -> 0
            }
            if (sign != 0) {
                if (lastSign != 0 && sign != lastSign) zeroCrossings++
                lastSign = sign
            }

            // 10 ms level accumulation (160 samples)
            frame10SumSq += d * d
            frame10Pos++
            if (frame10Pos == FRAME10) {
                frame10Pos = 0
                if (frame10Count < maxFrames10ms) {
                    if (frame10Count == frame10Levels.size) frame10Levels = frame10Levels.copyOf(frame10Levels.size * 2)
                    frame10Levels[frame10Count++] = sqrt(frame10SumSq / FRAME10)
                }
                frame10SumSq = 0.0
            }

            // 20 ms frame for the theta-PLL (320 samples)
            val diff = d - frame20Prev
            frame20Prev = d
            frame20SumSq += d * d
            frame20SumDiffSq += diff * diff
            frame20Pos++
            if (sign != 0) {
                if (frame20LastSign != 0 && sign != frame20LastSign) frame20Crossings++
                frame20LastSign = sign
            }
            if (frame20Pos == FRAME20) {
                frame20Pos = 0
                val rms = if (frame20SumSq > 0.0) sqrt(frame20SumSq / FRAME20) / 32768.0 else 0.0
                val zcr = frame20Crossings.toDouble() / FRAME20
                val hf = if (frame20SumSq > 0.0) frame20SumDiffSq / frame20SumSq else 0.0
                theta.step(rms, zcr, hf)
                frame20SumSq = 0.0
                frame20SumDiffSq = 0.0
                frame20Crossings = 0
                frame20LastSign = 0
            }

            // Rank15 sliding window (32 ms window, 10 ms hop)
            ring[ringPos] = s
            ringPos = (ringPos + 1) % RANK15_N
            hopCount++
            if (hopCount == RANK15_HOP) {
                hopCount = 0
                hopFrames++
                if (totalSamples >= RANK15_N && hopFrames % rank15Stride == 0L) {
                    if (r15Frames < maxRank15Frames) rank15Frame()
                    else r15Capped = true
                }
            }
        }
    }

    private fun rank15Frame() {
        r15Frames++
        var power = 0.0
        for (i in 0 until RANK15_N) {
            val v = ring[(ringPos + i) % RANK15_N] / 32768.0
            power += v * v
            re[i] = v * hann[i]
            im[i] = 0.0
        }
        if (power < RANK15_N * 1e-6) return // silent window: no code, as in the Rank15 sketch
        fft512(re, im)
        bandEnergy.fill(0.0)
        for (k in 0..RANK15_N / 2) {
            val b = bandOf[k]
            if (b >= 0) bandEnergy[b] += re[k] * re[k] + im[k] * im[k]
        }
        // top five bands by descending energy, ties to the lower band index (3 bits each = 15-bit code)
        var code = 0
        var used = 0
        for (pick in 0 until 5) {
            var best = -1
            for (b in 0 until BANDS) {
                if (used and (1 shl b) != 0) continue
                if (best < 0 || bandEnergy[b] > bandEnergy[best]) best = b
            }
            if (best < 0) break
            used = used or (1 shl best)
            code = (code shl 3) or best
            if (pick == 0) r15TopBand[best]++
        }
        var total = 0.0
        for (b in 0 until BANDS) total += bandEnergy[b]
        if (total > 0.0) for (b in 0 until BANDS) r15BandSum[b] += bandEnergy[b] / total
        r15Codes++
        if (!r15Seen[code]) {
            r15Seen[code] = true
            r15Distinct++
        }
    }

    fun finish(): PcmAggregate {
        check(!finished) { "aggregator already finished" }
        finished = true
        val durationMs = totalSamples * 1000L / PcmResampler16k.TARGET_RATE
        val meanSq = if (totalSamples > 0) sumSquares / totalSamples else 0.0
        val rms = if (meanSq > 0.0) sqrt(meanSq) else 0.0
        val meanAbs = if (totalSamples > 0) sumAbs / totalSamples else 0.0

        val levels = frame10Levels.copyOf(frame10Count)
        val sorted = levels.copyOf().also { it.sort() }
        val p10 = percentile(sorted, 0.10)
        val p50 = percentile(sorted, 0.50)
        val p90 = percentile(sorted, 0.90)

        val floorDb = dbOf(p10)
        val onThr = max(floorDb + 10.0, -70.0)
        val offThr = max(floorDb + 5.0, -76.0)
        var activeFrames = 0
        var boundaries = 0
        var active = false
        var lastBoundary = -100000
        val intervals = IntArray(frame10Count)
        var intervalCount = 0
        for (i in 0 until frame10Count) {
            val db = dbOf(levels[i])
            if (db > onThr) {
                activeFrames++
                if (!active) {
                    active = true
                    if (i - lastBoundary >= REFRACTORY_FRAMES) {
                        if (lastBoundary >= 0) {
                            intervals[intervalCount++] = (i - lastBoundary) * 10
                        }
                        boundaries++
                        lastBoundary = i
                    }
                }
            } else if (active && db < offThr) {
                active = false
            }
        }

        var medianMs = 0.0
        var cv = 0.0
        var rateHz = 0.0
        if (intervalCount > 0) {
            val used = intervals.copyOf(intervalCount).also { it.sort() }
            medianMs = medianOf(used).toDouble()
            var mean = 0.0
            for (v in used) mean += v
            mean /= intervalCount
            var varSum = 0.0
            for (v in used) {
                val d = v - mean
                varSum += d * d
            }
            val std = sqrt(varSum / intervalCount)
            cv = if (mean > 0.0) std / mean else 0.0
            rateHz = if (medianMs > 0.0) 1000.0 / medianMs else 0.0
        }

        val rank15 = Rank15Summary(
            frames = r15Frames,
            codes = r15Codes,
            distinctCodes = r15Distinct,
            topBandCounts = r15TopBand.toList(),
            bandEnergyFractions = if (r15Codes > 0) (0 until BANDS).map { r15BandSum[it] / r15Codes } else (0 until BANDS).map { 0.0 },
            analyzedMs = r15Frames.toLong() * 10L * rank15Stride.coerceAtLeast(1),
            stride = rank15Stride.coerceAtLeast(1),
            capped = r15Capped,
        )

        val activeRatio = if (frame10Count > 0) activeFrames.toDouble() / frame10Count else 0.0
        return PcmAggregate(
            sampleRate = PcmResampler16k.TARGET_RATE,
            channels = 1,
            bitsPerSample = 16,
            samples = totalSamples,
            durationMs = durationMs,
            rmsDbfs = dbOf(rms),
            peakDbfs = dbOf(peakAbs.toDouble()),
            meanAbsDbfs = dbOf(meanAbs),
            zeroCrossingRate = if (totalSamples > 0) zeroCrossings.toDouble() / totalSamples else 0.0,
            activeFrameRatio = activeRatio,
            frames10ms = frame10Count,
            frameRmsP10Dbfs = dbOf(p10),
            frameRmsMedianDbfs = dbOf(p50),
            frameRmsP90Dbfs = dbOf(p90),
            syllableBoundaries = boundaries,
            syllableRateHz = rateHz,
            syllableMedianIntervalMs = medianMs,
            syllableIntervalCv = cv,
            thetaRateHz = theta.rateSps,
            thetaPeriodMs = theta.periodMs,
            thetaLocked = theta.locked,
            thetaLockScore = theta.lockScore,
            thetaBoundaries = theta.boundaries,
            rank15 = rank15,
        )
    }

    companion object {
        const val FRAME10 = 160
        const val FRAME20 = 320
        const val RANK15_N = 512
        const val RANK15_HOP = 160
        const val BANDS = 8
        private const val REFRACTORY_FRAMES = 10 // 100 ms
        private val edges = intArrayOf(70, 1021, 1397, 1699, 2647, 3557, 4919, 7507, 11197)
        private val hann = DoubleArray(RANK15_N) { 0.5 - 0.5 * cos(2.0 * Math.PI * it / (RANK15_N - 1)) }
        private val bandOf = IntArray(RANK15_N / 2 + 1) { i ->
            val hz = i * 16000.0 / RANK15_N
            var b = -1
            for (k in 0 until edges.lastIndex) if (hz >= edges[k] && hz < edges[k + 1]) { b = k; break }
            b
        }

        fun dbOf(v: Double): Double = if (v <= 0.0) -120.0 else max(-120.0, 20.0 * log10(v / 32768.0))

        private fun percentile(sorted: DoubleArray, q: Double): Double {
            if (sorted.isEmpty()) return 0.0
            val pos = q * (sorted.size - 1)
            val lo = floor(pos).toInt().coerceIn(0, sorted.size - 1)
            val hi = (lo + 1).coerceAtMost(sorted.size - 1)
            val frac = pos - lo
            return sorted[lo] * (1.0 - frac) + sorted[hi] * frac
        }

        private fun medianOf(sorted: IntArray): Int =
            if (sorted.isEmpty()) 0 else sorted[sorted.size / 2]

        /** In-place radix-2 FFT of the fixed 512-point window (same loop order as Rank15BandOnset). */
        fun fft512(re: DoubleArray, im: DoubleArray) {
            val n = RANK15_N
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
                j = j xor bit
                if (i < j) {
                    val x = re[i]; re[i] = re[j]; re[j] = x
                    val y = im[i]; im[i] = im[j]; im[j] = y
                }
            }
            var size = 2
            while (size <= n) {
                val angle = -2.0 * Math.PI / size
                val wr = cos(angle)
                val wi = sin(angle)
                for (start in 0 until n step size) {
                    var r = 1.0
                    var q = 0.0
                    for (i in start until start + size / 2) {
                        val k = i + size / 2
                        val tr = r * re[k] - q * im[k]
                        val ti = r * im[k] + q * re[k]
                        re[k] = re[i] - tr; im[k] = im[i] - ti
                        re[i] += tr; im[i] += ti
                        val nr = r * wr - q * wi
                        q = r * wi + q * wr
                        r = nr
                    }
                }
                size *= 2
            }
        }
    }
}

/**
 * Lightweight energy-gated theta-PLL syllable-rhythm tracker (20 ms frames, 2–8 Hz), ported from
 * the `theta_pll_bezier.py` research prototype (energy gate with hysteresis + hangover, 3-frame
 * theta-band envelope, local-maximum phase observations, phase reset, EMA period target eased by
 * a cubic-Bezier smoothstep). Only summary numbers are exposed.
 */
internal class ThetaPll(
    private val frameMs: Double = 20.0,
    private val fMinHz: Double = 2.0,
    private val fMaxHz: Double = 8.0,
    private val refractoryMs: Double = 100.0,
    private val gateOnDb: Double = 8.0,
    private val gateOffDb: Double = 3.0,
    private val floorWinMs: Double = 2500.0,
    private val hangMs: Double = 80.0,
    private val relockGapMs: Double = 140.0,
    private val minGateRunMs: Double = 80.0,
    private val envSmoothFrames: Int = 3,
    private val kp: Double = 0.5,
    private val periodEmaAlpha: Double = 0.35,
    private val bezierSpanMs: Double = 320.0,
    private val peakRatio: Double = 0.12,
    private val minDbfs: Double = -62.0,
    private val zcrMin: Double = 0.030,
    private val hfMin: Double = 0.014,
    private val smoothPeriod: Boolean = true,
    private val spikeMedian: Boolean = true,
) {
    private val fps = 1000.0 / frameMs
    private val refractoryFrames = max(1.0, refractoryMs / frameMs)
    private val floorWin = max(1, Math.round(floorWinMs / frameMs).toInt())
    private val hangFrames = max(0, Math.round(hangMs / frameMs).toInt())
    private val relockGapFrames = max(1, Math.round(relockGapMs / frameMs).toInt())
    private val minGateRun = max(1, Math.round(minGateRunMs / frameMs).toInt())
    private val tMinFrames = fps / fMaxHz
    private val tMaxFrames = fps / fMinHz
    private val spanFrames = max(1.0, bezierSpanMs / frameMs)

    private var n = 0
    private val dbHist = DoubleArray(3)
    private var dbHistN = 0
    private val cap = floorWin + 2
    // Monotonic deques kept as circular buffers so a long steady rise can never run off the end.
    private val floorIdx = IntArray(cap)
    private val floorVal = DoubleArray(cap)
    private var fHead = 0
    private var fCount = 0
    private val maxIdx = IntArray(cap)
    private val maxVal = DoubleArray(cap)
    private var mHead = 0
    private var mCount = 0
    private var floorDb = -90.0
    private var peakRef = 0.0
    private var gate = false
    private var prevGate = false
    private var prevRunFrames = 0
    private var hang = 0
    private var runFrames = 0
    private var offFrames = 0
    private val envHist = DoubleArray(3)
    private var envN = 0
    private var envPrev2 = 0.0
    private var envPrev1 = 0.0
    private var phi = 0.0
    private var lastBoundaryFrame = -100000
    private var lastBoundary = false

    // Cubic-Bezier period curve (x control points 0, 1/3, 2/3, 1; y = p0..p3): smoothstep between anchors.
    private var p0 = fps / 5.0
    private var p1 = p0
    private var p2 = p0
    private var p3 = p0
    private var bu = 1.0
    private var periodValue = p0
    private var tEmaFrames = fps / 5.0
    private var haveInterval = false

    var boundaries = 0
        private set
    var locked = false
        private set
    private var lockErrSum = 0.0
    private var lockObs = 0

    val rateSps: Double get() = fps / periodValue
    val periodMs: Double get() = periodValue * frameMs
    val lockScore: Double get() = if (lockObs == 0) 0.0 else (1.0 - (lockErrSum / lockObs) / Math.PI).coerceIn(0.0, 1.0)
    val thetaEnv: Double get() = envPrev1

    private fun clampPeriod(x: Double) = x.coerceIn(tMinFrames, tMaxFrames)

    private fun setTarget(tTarget: Double) {
        val t3 = clampPeriod(tTarget)
        if (!smoothPeriod) {
            p0 = t3; p1 = t3; p2 = t3; p3 = t3; bu = 1.0; periodValue = t3
            return
        }
        val t0 = clampPeriod(periodValue)
        p0 = t0; p1 = t0; p2 = t3; p3 = t3
        bu = 0.0
        periodValue = t0
    }

    private fun bezierStep(): Double {
        if (bu < 1.0) {
            bu = minOf(1.0, bu + 1.0 / spanFrames)
            val u = bu
            val v = 1.0 - u
            periodValue = (v * v * v) * p0 + (3.0 * v * v * u) * p1 + (3.0 * v * u * u) * p2 + (u * u * u) * p3
        }
        return periodValue
    }

    private fun median3(db: Double): Double {
        dbHist[0] = dbHist[1]; dbHist[1] = dbHist[2]; dbHist[2] = db
        if (dbHistN < 3) dbHistN++
        if (!spikeMedian) return db
        if (dbHistN == 1) return db
        if (dbHistN == 2) return 0.5 * (dbHist[1] + dbHist[2])
        var a = dbHist[0]; var b = dbHist[1]; var c = dbHist[2]
        if (a > b) { val t = a; a = b; b = t }
        if (b > c) { val t = b; b = c; c = t }
        if (a > b) b = a
        return b
    }

    private fun updateFloor(dbMed: Double) {
        val i = n
        while (fCount > 0) {
            val t = (fHead + fCount - 1) % cap
            if (floorVal[t] >= dbMed) fCount-- else break
        }
        val pos = (fHead + fCount) % cap
        floorVal[pos] = dbMed
        floorIdx[pos] = i
        fCount++
        val lo = i - floorWin + 1
        while (fCount > 0 && floorIdx[fHead] < lo) {
            fHead = (fHead + 1) % cap
            fCount--
        }
        floorDb = floorVal[fHead]
    }

    private fun updatePeakRef(amp: Double) {
        val i = n - 1
        while (mCount > 0) {
            val t = (mHead + mCount - 1) % cap
            if (maxVal[t] <= amp) mCount-- else break
        }
        val pos = (mHead + mCount) % cap
        maxVal[pos] = amp
        maxIdx[pos] = i
        mCount++
        val lo = i - floorWin + 1
        while (mCount > 0 && maxIdx[mHead] < lo) {
            mHead = (mHead + 1) % cap
            mCount--
        }
        peakRef = maxVal[mHead]
    }

    /** Consume one 20 ms frame: linear RMS 0..1, zero-crossing rate and first-difference HF ratio. */
    fun step(rms: Double, zcr: Double = 1.0, hfRatio: Double = 1.0): Boolean {
        val frame = n
        n += 1
        val db = 20.0 * log10(max(rms, 1e-9))
        val dbMed = median3(db)
        updateFloor(dbMed)
        val onThr = max(floorDb + gateOnDb, minDbfs)
        val offThr = max(floorDb + gateOffDb, minDbfs)
        val zcrOk = zcr >= zcrMin && hfRatio >= hfMin

        // theta-band sonority envelope: 3-frame moving average of linear RMS
        envHist[0] = envHist[1]; envHist[1] = envHist[2]; envHist[2] = rms
        if (envN < envSmoothFrames) envN++
        val env = if (envSmoothFrames == 1) rms else (envHist[0] + envHist[1] + envHist[2]) / 3.0

        // energy gate with hysteresis and hangover
        if (!gate) {
            offFrames++
            if (dbMed > onThr && zcrOk) {
                gate = true
                hang = hangFrames
                runFrames = 0
                offFrames = 0
            } else if (locked && offFrames >= relockGapFrames) {
                phi = 0.0
                envPrev2 = 0.0
                envPrev1 = 0.0
                locked = false
                lastBoundaryFrame = -1
            }
        } else {
            if (dbMed > offThr && zcrOk) hang = hangFrames
            else if (hang > 0) hang--
            else {
                gate = false
                offFrames = 1
                runFrames = 0
            }
        }

        updatePeakRef(env)

        var boundary = false
        val boundaryFrame = frame - 1
        if (gate) {
            runFrames++
            offFrames = 0
            val tFrames = bezierStep()
            val omega = 2.0 * Math.PI / tFrames
            phi = wrap2Pi(phi + omega)
            val isPeak = envPrev1 > envPrev2 && envPrev1 >= env && envPrev1 > 0.0
            if (isPeak && prevGate && prevRunFrames >= minGateRun && envPrev1 >= peakRatio * peakRef) {
                val since = boundaryFrame - lastBoundaryFrame
                if (since.toDouble() >= refractoryFrames) {
                    boundary = true
                    locked = true
                    val err = wrapPi(0.0 - phi)
                    lockErrSum += abs(err)
                    lockObs++
                    phi = wrap2Pi(phi + kp * err)
                    if (lastBoundaryFrame >= 0) {
                        val tMeas = since.toDouble()
                        if (!haveInterval) {
                            tEmaFrames = tMeas
                            haveInterval = true
                        } else {
                            tEmaFrames += periodEmaAlpha * (tMeas - tEmaFrames)
                        }
                        setTarget(tEmaFrames)
                    }
                    lastBoundaryFrame = boundaryFrame
                    boundaries++
                }
            }
        }
        envPrev2 = envPrev1
        envPrev1 = env
        prevGate = gate
        prevRunFrames = runFrames
        lastBoundary = boundary
        return boundary
    }

    private companion object {
        fun wrapPi(x: Double): Double {
            var v = Math.IEEEremainder(x, 2.0 * Math.PI)
            if (v <= -Math.PI) v += 2.0 * Math.PI
            if (v > Math.PI) v -= 2.0 * Math.PI
            return v
        }

        fun wrap2Pi(x: Double): Double {
            var v = x % (2.0 * Math.PI)
            if (v < 0.0) v += 2.0 * Math.PI
            return v
        }
    }
}
