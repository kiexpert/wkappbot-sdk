package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Synthetic-only tests for the Android-free PCM probe core (no real recordings, no Android types):
 * determinism, resampling/downmix arithmetic, aggregate-only statistics and the privacy shape of the
 * JSON answer (numbers and booleans only, never a path, name or audio string).
 */
class PcmProbeCoreTest {

    private class Collected {
        val out = ArrayList<Short>()
        val sink: (ShortArray, Int) -> Unit = { s, n -> for (i in 0 until n) out.add(s[i]) }
    }

    private fun sineStream(rate: Int, freq: Double, samples: Int, amp: Double, channels: Int = 1): ShortArray {
        val out = ShortArray(samples * channels)
        for (i in 0 until samples) {
            val v = (sin(2.0 * PI * freq * i / rate) * amp).toInt().coerceIn(-32768, 32767).toShort()
            for (c in 0 until channels) out[i * channels + c] = v
        }
        return out
    }

    /** 16 kHz mono: [burstMs] of a 1 kHz tone followed by [gapMs] of silence, repeated [bursts] times. */
    private fun burstStream(bursts: Int, burstMs: Int, gapMs: Int, amp: Double = 12000.0): ShortArray {
        val burst = 16000 * burstMs / 1000
        val gap = 16000 * gapMs / 1000
        val out = ShortArray(bursts * (burst + gap))
        var off = 0
        for (b in 0 until bursts) {
            for (i in 0 until burst) out[off + i] = (sin(2.0 * PI * 1000.0 * i / 16000.0) * amp).toInt().toShort()
            off += burst + gap
        }
        return out
    }

    /** 16 kHz mono 1 kHz tone amplitude-modulated at [modHz] (full-depth envelope, zero at the trough). */
    private fun amStream(seconds: Int, modHz: Double = 4.0): ShortArray {
        val n = 16000 * seconds
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i / 16000.0
            val env = 0.5 + 0.5 * sin(2.0 * PI * modHz * t)
            out[i] = (env * 0.35 * sin(2.0 * PI * 1000.0 * t) * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    private fun aggregateMono(samples: ShortArray, chunk: Int = 1600, rank15Stride: Int = 1): PcmAggregate {
        val agg = PcmAggregator(rank15Stride = rank15Stride)
        var i = 0
        while (i < samples.size) {
            val n = minOf(chunk, samples.size - i)
            agg.feed(samples.copyOfRange(i, i + n), n)
            i += n
        }
        return agg.finish()
    }

    private fun leaves(v: Any?): List<Any?> = when (v) {
        is JSONObject -> v.keys().asSequence().flatMap { leaves(v.get(it)) }.toList()
        is JSONArray -> (0 until v.length()).flatMap { leaves(v.get(it)) }.toList()
        else -> listOf(v)
    }

    // ---- resampler / downmix -----------------------------------------------------------------------------------

    @Test fun resamplerTurnsOneSecondOf48kStereoIntoExact16kMono() {
        val input = sineStream(48000, 440.0, 48000, 16384.0, channels = 2)
        val c = Collected()
        val r = PcmResampler16k(48000, 2, c.sink)
        r.feed(input, input.size)
        r.finish()
        assertEquals(16000L, r.produced)
        assertEquals(16000, c.out.size)
        var sumSq = 0.0
        var crossings = 0
        var last = 0
        for (s in c.out) {
            sumSq += s.toDouble() * s
            if ((s > 0 && last < 0) || (s < 0 && last > 0)) crossings++
            if (s != 0.toShort()) last = s.toInt()
        }
        val rms = sqrt(sumSq / c.out.size)
        assertTrue("rms $rms", abs(rms - 16384.0 / sqrt(2.0)) < 600.0)
        // 440 Hz over 1 s = 880 sign changes at any sample rate
        assertTrue("crossings $crossings", abs(crossings - 880) <= 12)
    }

    @Test fun resamplerChunkingDoesNotChangeTheOutput() {
        val input = sineStream(48000, 313.0, 4800, 9000.0, channels = 2)
        val whole = Collected()
        val a = PcmResampler16k(48000, 2, whole.sink)
        a.feed(input, input.size)
        a.finish()

        for (step in listOf(2, 14, 96, 480, 1002, 4096)) {
            val chunked = Collected()
            val b = PcmResampler16k(48000, 2, chunked.sink)
            var i = 0
            while (i < input.size) {
                val n = minOf(step, input.size - i)
                b.feed(input.copyOfRange(i, i + n), n)
                i += n
            }
            b.finish()
            assertEquals("chunk step $step size", whole.out.size, chunked.out.size)
            assertEquals("chunk step $step output", whole.out, chunked.out)
        }
    }

    @Test fun resamplerDownmixAveragesChannels() {
        // 16 kHz source: step = 1, so every output sample is exactly the mono frame value.
        val input = shortArrayOf(10000, 20000, 10000, 20000, -10000, 10000, 8000, 8000)
        val c = Collected()
        val r = PcmResampler16k(16000, 2, c.sink)
        r.feed(input, input.size)
        r.finish()
        assertEquals(listOf<Short>(15000, 15000, 0, 8000), c.out)
    }

    // ---- aggregate statistics ----------------------------------------------------------------------------------

    @Test fun silenceProducesNoBoundariesNoCodesAndFloorRms() {
        val a = aggregateMono(ShortArray(32000))
        assertEquals(32000L, a.samples)
        assertEquals(2000L, a.durationMs)
        assertTrue(a.rmsDbfs <= -119.0)
        assertEquals(0.0, a.activeFrameRatio, 0.0)
        assertEquals(0, a.syllableBoundaries)
        assertEquals(0.0, a.syllableRateHz, 0.0)
        assertEquals(0, a.thetaBoundaries)
        assertEquals(0, a.rank15.codes)
        assertEquals(0, a.rank15.distinctCodes)
        assertTrue(a.rank15.frames > 0)
    }

    @Test fun fourHertzBurstsYieldFourHertzSyllableBoundaries() {
        // 20 bursts x (100 ms tone + 150 ms gap) = 5 s, period 250 ms => 4 Hz
        val a = aggregateMono(burstStream(20, 100, 150))
        assertEquals(5000L, a.durationMs)
        assertEquals(20, a.syllableBoundaries)
        assertTrue("rate ${a.syllableRateHz}", abs(a.syllableRateHz - 4.0) < 0.05)
        assertTrue("median ${a.syllableMedianIntervalMs}", abs(a.syllableMedianIntervalMs - 250.0) < 0.5)
        assertTrue("cv ${a.syllableIntervalCv}", a.syllableIntervalCv < 0.05)
        assertTrue("active ${a.activeFrameRatio}", a.activeFrameRatio in 0.35..0.45)
        assertTrue("rms ${a.rmsDbfs}", a.rmsDbfs > -30.0)
    }

    @Test fun pureToneHasNoSyllableBoundaries() {
        val a = aggregateMono(sineStream(16000, 500.0, 32000, 12000.0))
        assertEquals(0, a.syllableBoundaries)
        assertEquals(0.0, a.syllableRateHz, 0.0)
    }

    @Test fun rank15TopBandFollowsTheToneBand() {
        // 2000 Hz falls in band 3 (1699..2647 Hz) of the 8 Rank15 bands.
        val a = aggregateMono(sineStream(16000, 2000.0, 32000, 10000.0))
        assertTrue("codes ${a.rank15.codes}", a.rank15.codes > 150)
        val top = a.rank15.topBandCounts.indices.maxByOrNull { a.rank15.topBandCounts[it] }
        assertEquals(3, top)
        assertTrue(a.rank15.distinctCodes >= 1)
        assertEquals(8, a.rank15.topBandCounts.size)
        assertEquals(8, a.rank15.bandEnergyFractions.size)
        assertEquals(1.0, a.rank15.bandEnergyFractions.sum(), 0.02)
        assertFalse(a.rank15.capped)
    }

    @Test fun rank15StrideIsReportedAndCapsTheFftCount() {
        val samples = sineStream(16000, 2000.0, 16000 * 2, 10000.0) // 2 s = 200 hops
        val agg = PcmAggregator(rank15Stride = 4, maxRank15Frames = 20)
        agg.feed(samples, samples.size)
        val a = agg.finish()
        assertTrue(a.rank15.frames <= 20)
        assertTrue(a.rank15.capped)
        assertEquals(4, a.rank15.stride)
    }

    @Test fun streamingFeedMatchesSingleFeed() {
        val samples = burstStream(6, 80, 120)
        val one = aggregateMono(samples, chunk = samples.size)
        val small = aggregateMono(samples, chunk = 7)
        assertEquals(one.toJson().toString(), small.toJson().toString())
    }

    @Test fun thetaPllTracksFourHertzModulation() {
        val a = aggregateMono(amStream(10, 4.0)) // 10 s of a 4 Hz amplitude-modulated tone
        assertTrue("theta boundaries ${a.thetaBoundaries}", a.thetaBoundaries in 30..42)
        assertTrue("theta rate ${a.thetaRateHz}", abs(a.thetaRateHz - 4.0) < 0.3)
        assertTrue("theta period ${a.thetaPeriodMs}", abs(a.thetaPeriodMs - 250.0) < 30.0)
        assertTrue("theta lock ${a.thetaLockScore}", a.thetaLockScore >= 0.75)
        assertTrue("theta locked", a.thetaLocked)
    }

    @Test fun thetaPllSurvivesALongSteadyRiseWithoutOverflow() {
        // 6 s of a tone rising 1 dB per 20 ms frame: monotonic deques must wrap, never overflow.
        val n = 16000 * 6
        val out = ShortArray(n)
        for (i in 0 until n) {
            val frame = i / 320
            val amp = (0.02 * Math.pow(10.0, frame * 0.05)).coerceAtMost(0.9)
            out[i] = (amp * sin(2.0 * PI * 700.0 * i / 16000.0) * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
        }
        val a = aggregateMono(out)
        assertTrue(a.thetaRateHz >= 2.0 && a.thetaRateHz <= 8.0)
    }

    @Test fun thetaPllStaysQuietOnDigitalSilence() {
        val a = aggregateMono(ShortArray(16000 * 6))
        assertEquals(0, a.thetaBoundaries)
        assertFalse(a.thetaLocked)
        assertEquals(0.0, a.thetaLockScore, 0.0)
    }

    // ---- privacy shape -----------------------------------------------------------------------------------------

    @Test fun aggregateJsonCarriesNumbersAndBooleansOnly() {
        val a = aggregateMono(burstStream(4, 100, 150))
        val json = a.toJson()
        val values = leaves(json)
        assertTrue(values.isNotEmpty())
        for (v in values) {
            assertTrue("aggregate JSON leaf is not a number/boolean: ${v?.javaClass?.name}",
                v is Number || v is Boolean)
        }
        val text = json.toString()
        assertFalse(text.contains("/"))
        assertFalse(text.contains("\"name\""))
        assertFalse(text.contains("\"path\""))
        for (key in listOf("sampleRate", "channels", "bitsPerSample", "samples", "durationMs", "rmsDbfs",
            "peakDbfs", "meanAbsDbfs", "zeroCrossingRate", "activeFrameRatio", "frames10ms",
            "syllableBoundaries", "syllableRateHz", "thetaRateHz", "thetaLocked", "rank15")) {
            assertTrue("missing key $key", json.has(key))
        }
    }

    // ---- policy ------------------------------------------------------------------------------------------------

    @Test fun policyRefusesUrlsRelativeAndBlankPaths() {
        assertNull(PcmProbePolicy.validatePath("/sdcard/Recordings/Call/20261228_101500.m4a"))
        assertNotNull(PcmProbePolicy.validatePath(""))
        assertNotNull(PcmProbePolicy.validatePath("   "))
        assertNotNull(PcmProbePolicy.validatePath("https://example.com/a.m4a"))
        assertNotNull(PcmProbePolicy.validatePath("file:///sdcard/a.m4a"))
        assertNotNull(PcmProbePolicy.validatePath("Recordings/Call/a.m4a"))
        assertEquals("invalid_arguments", PcmProbePolicy.validatePath("http://x/a.m4a")?.code)
    }

    @Test fun policyChecksIdAndClampsNumericArguments() {
        assertNull(PcmProbePolicy.validateId(1L))
        assertEquals("invalid_arguments", PcmProbePolicy.validateId(0L)?.code)
        assertEquals("invalid_arguments", PcmProbePolicy.validateId(-5L)?.code)
        assertEquals(PcmProbePolicy.DEFAULT_MAX_SECONDS, PcmProbePolicy.maxSeconds(null))
        assertEquals(1, PcmProbePolicy.maxSeconds(0))
        assertEquals(PcmProbePolicy.MAX_SECONDS_LIMIT, PcmProbePolicy.maxSeconds(999_999))
        assertEquals(30, PcmProbePolicy.maxSeconds(30))
        assertEquals(PcmProbePolicy.DEFAULT_LIST_LIMIT, PcmProbePolicy.listLimit(null))
        assertEquals(PcmProbePolicy.MAX_LIST_LIMIT, PcmProbePolicy.listLimit(10_000))
        assertEquals(7, PcmProbePolicy.listLimit(7))
    }

    @Test fun policyStatesOwnerOptInOffAndPermissionRequired() {
        assertEquals("owner_opt_in_off", PcmProbePolicy.ownerOff().code)
        assertTrue(PcmProbePolicy.ownerOff().message.contains("owner"))
        assertEquals("media_audio", PcmProbePolicy.permissionRequired().message.removePrefix("call perm_request for: "))
        assertEquals("media_pcm_probe", PcmProbePolicy.TOOL)
    }

    @Test fun resamplerRefusesRatesAndChannelsOutsideBounds() {
        val c = Collected()
        var threw = false
        try { PcmResampler16k(4000, 1, c.sink) } catch (e: IllegalArgumentException) { threw = true }
        assertTrue(threw)
        threw = false
        try { PcmResampler16k(16000, 3, c.sink) } catch (e: IllegalArgumentException) { threw = true }
        assertTrue(threw)
    }
}
