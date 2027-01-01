package kr.kivilab.appbot.ui

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
import kotlin.math.max
import kotlin.math.sin

/** Local-only dictation clip ring: files, metadata, cap, encoders, isolation and the pipeline hook.
 * Synthetic samples only; no microphone, model, network or archive database is opened. */
class DictationClipRingTest {
    private fun tempDir(): File = Files.createTempDirectory("dictation-clip-test").toFile()

    private fun File.deleteTree() { walkBottomUp().forEach { runCatching { it.delete() } } }

    private fun pcm(count: Int, first: Short = 100): ShortArray = ShortArray(count) { if (it == 0) first else (it % 7).toShort() }

    /** Deterministic speech-like signal: a harmonic voice (190/570/1330 Hz) plus broadband noise, syllable-modulated. */
    private fun speech(count: Int, seed: Int = 1, amplitude: Double = 6_000.0, rateHz: Int = 16_000): ShortArray {
        val out = ShortArray(count)
        var state = 0x2545F4914F6CDDL xor (seed.toLong() * 0x9E3779B97F4A7C1L)
        var previous = 0.0
        var high = 0.0
        for (i in 0 until count) {
            state = state * 6364136223846793005L + 1442695040888963407L
            val white = ((state ushr 33) % 2001 - 1000) / 1000.0
            high = 0.85 * (high + white - previous)
            previous = white
            val t = i.toDouble() / rateHz
            val envelope = 0.55 + 0.45 * sin(2 * PI * 4.0 * t)
            val voice = 0.6 * sin(2 * PI * 190.0 * t) + 0.3 * sin(2 * PI * 570.0 * t) + 0.15 * sin(2 * PI * 1330.0 * t)
            out[i] = (amplitude * envelope * (0.5 * voice + 0.5 * high)).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /** Deterministic whisper-like signal: broadband noise above ~1 kHz, syllable-modulated, at a low level. */
    private fun whisper(count: Int, amplitude: Double = 2_000.0, rateHz: Int = 16_000): ShortArray {
        val out = ShortArray(count)
        var state = 0x123456789ABCDEFL
        var previous = 0.0
        var high = 0.0
        for (i in 0 until count) {
            state = state * 6364136223846793005L + 1442695040888963407L
            val white = ((state ushr 33) % 2001 - 1000) / 1000.0
            high = 0.9 * (high + white - previous)
            previous = white
            val envelope = 0.35 + 0.65 * abs(sin(2 * PI * 3.0 * i / rateHz))
            out[i] = (amplitude * envelope * high).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /** Deterministic low-frequency periodic burst: a 75 Hz carrier gated at 1.2 Hz, the shape of a snore. */
    private fun snore(count: Int, amplitude: Double = 9_000.0, rateHz: Int = 16_000): ShortArray {
        val out = ShortArray(count)
        for (i in 0 until count) {
            val t = i.toDouble() / rateHz
            val gate = max(0.0, sin(2 * PI * 1.2 * t))
            val carrier = sin(2 * PI * 75.0 * t) + 0.12 * sin(2 * PI * 150.0 * t)
            out[i] = (amplitude * gate * gate * carrier).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /** Steady 120 Hz hum. */
    private fun hum(count: Int, amplitude: Double = 6_000.0, rateHz: Int = 16_000): ShortArray {
        val out = ShortArray(count)
        for (i in 0 until count) out[i] = (amplitude * sin(2 * PI * 120.0 * i / rateHz)).toInt().toShort()
        return out
    }

    /** Deterministic 20 ms speech-like syllable: harmonics (210/630 Hz) plus broadband noise at a steady level. */
    private fun syllable(count: Int, amplitude: Double = 5_000.0, rateHz: Int = 16_000): ShortArray {
        val out = ShortArray(count)
        var state = 0x7F4A7C15L
        for (i in 0 until count) {
            state = state * 6364136223846793005L + 1442695040888963407L
            val noise = ((state ushr 33) % 2001 - 1000) / 1000.0
            val t = i.toDouble() / rateHz
            val x = 0.6 * sin(2 * PI * 210.0 * t) + 0.3 * sin(2 * PI * 630.0 * t) + 0.3 * noise
            out[i] = (amplitude * x).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    private fun waitUntil(timeoutMs: Long = 4_000, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!done()) {
            check(System.nanoTime() < deadline) { "condition not reached in ${timeoutMs}ms" }
            Thread.sleep(5)
        }
    }

    private class FakeEncoder(private val body: ByteArray? = byteArrayOf(1, 2, 3), private val fail: Boolean = false) : DictationClipEncoder {
        override fun encode(pcm: ShortArray, count: Int, sampleRateHz: Int, out: File): Long? {
            if (fail) throw IllegalStateException("encoder failed")
            val bytes = body ?: return null
            out.writeBytes(bytes)
            return out.length()
        }
    }

    @Test fun wavEncoderWritesRiffHeaderAndPcmBytes() {
        val dir = tempDir()
        try {
            val out = File(dir, "clip.wav")
            val pcm = pcm(10, first = 0x1234)
            val bytes = WavClipEncoder.encode(pcm, pcm.size, DictationClipFormat.SAMPLE_RATE_HZ, out)
            assertEquals(44L + 20L, bytes)
            assertEquals(44L + 20L, out.length())
            val raw = out.readBytes()
            assertEquals("RIFF", String(raw, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(raw, 8, 4, Charsets.US_ASCII))
            assertEquals("fmt ", String(raw, 12, 4, Charsets.US_ASCII))
            assertEquals("data", String(raw, 36, 4, Charsets.US_ASCII))
            assertEquals(16_000, leInt(raw, 24))
            assertEquals(1, leShort(raw, 22))
            assertEquals(16, leShort(raw, 34))
            assertEquals(20, leInt(raw, 40))
            assertEquals(0x34, raw[44].toInt() and 0xff)
            assertEquals(0x12, raw[45].toInt() and 0xff)
        } finally { dir.deleteTree() }
    }

    private fun leInt(b: ByteArray, at: Int) = (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8) or
        ((b[at + 2].toInt() and 0xff) shl 16) or ((b[at + 3].toInt() and 0xff) shl 24)
    private fun leShort(b: ByteArray, at: Int) = (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8)

    @Test fun metadataFieldsAndDurationMatchTheStoredClip() {
        val dir = tempDir()
        try {
            val store = DictationClipRingStore(dir)
            val samples = pcm(4_800)
            val meta = store.save("s7-1767225600123", 1_767_225_600_123L, "안녕하세요", samples, samples.size)
            assertNotNull(meta)
            meta!!
            assertEquals("s7-1767225600123", meta.id)
            assertEquals(1_767_225_600_123L, meta.atMs)
            assertEquals(300L, meta.durationMs)
            assertEquals("안녕하세요", meta.text)
            assertEquals(44L + 9_600L, meta.bytes)
            assertEquals("wav", meta.format)
            assertEquals("clip-s7-1767225600123.wav", meta.path)
            val file = File(dir, meta.path)
            assertTrue(file.isFile)
            assertEquals(meta.bytes, file.length())
            val indexed = JSONObject(File(dir, DictationClipFormat.INDEX_NAME).readText()).getJSONArray("clips").getJSONObject(0)
            for (key in listOf("id", "at_ms", "duration_ms", "text", "bytes", "format", "path")) assertTrue(key, indexed.has(key))
            assertEquals("안녕하세요", indexed.getString("text"))
            val summary = store.summary()
            assertEquals(1, summary.count)
            assertEquals(DictationClipFormat.MAX_CLIPS, summary.max)
            assertEquals(meta.bytes, summary.totalBytes)
            assertEquals(meta.path, summary.latestPath)
            assertEquals(meta.format, summary.latestFormat)
        } finally { dir.deleteTree() }
    }

    @Test fun ringKeepsOneHundredAndDeletesTheOldestFileAndMetadata() {
        val dir = tempDir()
        try {
            val store = DictationClipRingStore(dir)
            val samples = pcm(160)
            for (i in 0 until 105) {
                assertNotNull(store.save("s$i-1000", 1_000L + i, "문장$i", samples, samples.size))
            }
            val entries = store.entries()
            assertEquals(100, entries.size)
            assertEquals("s5-1000", entries.first().id)
            assertEquals("s104-1000", entries.last().id)
            for (i in 0 until 5) assertFalse(File(dir, "clip-s$i-1000.wav").exists())
            assertTrue(File(dir, "clip-s5-1000.wav").isFile)
            assertTrue(File(dir, "clip-s104-1000.wav").isFile)
            val clipFiles = dir.listFiles()!!.filter { it.name.startsWith("clip-") }
            assertEquals(100, clipFiles.size)
            val summary = store.summary()
            assertEquals(100, summary.count)
            assertEquals(100L * (44L + 320L), summary.totalBytes)
            assertEquals("clip-s104-1000.wav", summary.latestPath)
            assertEquals(1_104L, summary.latestAtMs)
        } finally { dir.deleteTree() }
    }

    @Test fun summaryDoesNotWaitForASlowEncoder() {
        val dir = tempDir()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val fast = DictationClipRingStore(dir)
            fast.save("s1-1", 1, "먼저", pcm(160), 160)
            val slow = object : DictationClipEncoder {
                override fun encode(pcm: ShortArray, count: Int, sampleRateHz: Int, out: File): Long? {
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    out.writeBytes(ByteArray(44 + count * 2))
                    return out.length()
                }
            }
            val store = DictationClipRingStore(dir, encoders = listOf(DictationClipFormat.WAV to slow))
            var saved: DictationClipMeta? = null
            val thread = Thread { saved = store.save("s2-2", 2, "느린 문장", pcm(480), 480) }
            thread.start()
            assertTrue(started.await(3, TimeUnit.SECONDS))
            val begin = System.nanoTime()
            val summary = fast.summary()
            val elapsedMs = (System.nanoTime() - begin) / 1_000_000
            assertEquals(1, summary.count) // the slow clip is not indexed yet
            assertTrue("summary() waited ${elapsedMs}ms for the encoder", elapsedMs < 500)
            assertEquals(listOf("s1-1"), fast.entries().map { it.id })
            release.countDown()
            thread.join(5_000)
            assertFalse(thread.isAlive)
            assertEquals(2, fast.summary().count)
            assertNotNull(saved)
            assertTrue(File(dir, "clip-s2-2.wav").isFile)
        } finally { release.countDown(); dir.deleteTree() }
    }

    @Test fun deleteAllDuringASlowEncodeDropsThatClipSafely() {
        val dir = tempDir()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val slow = object : DictationClipEncoder {
                override fun encode(pcm: ShortArray, count: Int, sampleRateHz: Int, out: File): Long? {
                    // One open stream like the real encoders: unlinking the temporary file keeps it gone.
                    FileOutputStream(out).use { stream ->
                        stream.write(ByteArray(8))
                        started.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        stream.write(ByteArray(44 + count * 2 - 8))
                    }
                    return 44L + count * 2L
                }
            }
            val store = DictationClipRingStore(dir, encoders = listOf(DictationClipFormat.WAV to slow))
            var saved: DictationClipMeta? = null
            val thread = Thread { saved = store.save("s9-9", 9, "삭제 중", pcm(480), 480) }
            thread.start()
            assertTrue(started.await(3, TimeUnit.SECONDS))
            val fast = DictationClipRingStore(dir)
            assertEquals(0, fast.summary().count)
            fast.deleteAll()
            release.countDown()
            thread.join(5_000)
            assertFalse(thread.isAlive)
            assertNull(saved)
            assertEquals(0, fast.summary().count)
            assertFalse(File(dir, "clip-s9-9.wav").exists())
            assertFalse(File(dir, "clip-s9-9.wav.part").exists())
        } finally { release.countDown(); dir.deleteTree() }
    }

    @Test fun deleteAllDuringFirstEncoderPreventsFallbackSave() {
        val dir = tempDir()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val wavCalls = AtomicInteger()
            val m4a = object : DictationClipEncoder {
                override fun encode(pcm: ShortArray, count: Int, sampleRateHz: Int, out: File): Long? {
                    FileOutputStream(out).use { stream ->
                        stream.write(ByteArray(8))
                        started.countDown()
                        release.await(5, TimeUnit.SECONDS)
                    }
                    // Fails after the delete: without the generation guard the ring would fall back to WAV now.
                    return null
                }
            }
            val wav = object : DictationClipEncoder {
                override fun encode(pcm: ShortArray, count: Int, sampleRateHz: Int, out: File): Long? {
                    wavCalls.incrementAndGet()
                    return WavClipEncoder.encode(pcm, count, sampleRateHz, out)
                }
            }
            val store = DictationClipRingStore(dir, encoders = listOf(
                DictationClipFormat.M4A to m4a, DictationClipFormat.WAV to wav))
            val generation = DictationClipRingStore.currentDeleteGeneration()
            var saved: DictationClipMeta? = null
            val thread = Thread { saved = store.save("s5-5", 5, "삭제 뒤 폴백", pcm(480), 480, generation) }
            thread.start()
            assertTrue(started.await(3, TimeUnit.SECONDS))
            store.deleteAll()
            release.countDown()
            thread.join(5_000)
            assertFalse(thread.isAlive)
            assertNull(saved)
            assertEquals(0, wavCalls.get())
            assertEquals(0, store.summary().count)
            assertFalse(File(dir, "clip-s5-5.m4a.part").exists())
            assertFalse(File(dir, "clip-s5-5.wav").exists())
            assertFalse(File(dir, "clip-s5-5.wav.part").exists())
        } finally { release.countDown(); dir.deleteTree() }
    }

    @Test fun queuedClipIsDroppedWhenDeleteAllHappensBeforeItRuns() {
        val dir = tempDir()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val slow = object : DictationClipEncoder {
                override fun encode(pcm: ShortArray, count: Int, sampleRateHz: Int, out: File): Long? {
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    out.writeBytes(ByteArray(44 + count * 2))
                    return out.length()
                }
            }
            val store = DictationClipRingStore(dir, encoders = listOf(DictationClipFormat.WAV to slow))
            val archiver = DictationClipArchiver(store)
            val first = speech(3_200, seed = 6)
            val queued = speech(3_200, seed = 7)
            archiver.offer("s6-6", 6, "먼저", first, first.size)
            assertTrue(started.await(3, TimeUnit.SECONDS))
            archiver.offer("s7-7", 7, "큐에서 대기", queued, queued.size) // offered before the full delete
            store.deleteAll()
            release.countDown()
            archiver.close()
            assertEquals(0L, archiver.saved)
            assertEquals(0, DictationClipRingStore(dir).summary().count)
            assertEquals(0, dir.listFiles()!!.count { it.name.startsWith("clip-") })
        } finally { release.countDown(); dir.deleteTree() }
    }

    @Test fun preferredEncoderWinsAndFailureFallsBackToWav() {
        val dir = tempDir()
        try {
            val preferred = DictationClipRingStore(dir, encoders = listOf(
                DictationClipFormat.M4A to FakeEncoder(byteArrayOf(9, 9)), DictationClipFormat.WAV to WavClipEncoder))
            val m4a = preferred.save("s1-10", 10, "가", pcm(100), 100)!!
            assertEquals("m4a", m4a.format)
            assertEquals("clip-s1-10.m4a", m4a.path)
            assertEquals(2L, m4a.bytes)

            val failing = DictationClipRingStore(dir, encoders = listOf(
                DictationClipFormat.M4A to FakeEncoder(fail = true), DictationClipFormat.WAV to WavClipEncoder))
            val wav = failing.save("s2-20", 20, "나", pcm(100), 100)!!
            assertEquals("wav", wav.format)
            assertEquals("clip-s2-20.wav", wav.path)
            assertFalse(File(dir, "clip-s2-20.m4a").exists())
            assertFalse(File(dir, "clip-s2-20.m4a.part").exists())

            val none = DictationClipRingStore(dir, encoders = listOf(
                DictationClipFormat.M4A to FakeEncoder(body = null), DictationClipFormat.WAV to FakeEncoder(body = null)))
            assertNull(none.save("s3-30", 30, "다", pcm(100), 100))
            assertFalse(none.entries().any { it.id == "s3-30" })
            // A null answer leaves no temporary file behind, even if an encoder already wrote part of it.
            assertFalse(File(dir, "clip-s3-30.m4a.part").exists())
            assertFalse(File(dir, "clip-s3-30.wav.part").exists())
            val writesThenThrows = object : DictationClipEncoder {
                override fun encode(pcm: ShortArray, count: Int, sampleRateHz: Int, out: File): Long? {
                    out.writeBytes(ByteArray(10)); throw IllegalStateException("half written")
                }
            }
            val throwing = DictationClipRingStore(dir, encoders = listOf(
                DictationClipFormat.M4A to writesThenThrows, DictationClipFormat.WAV to WavClipEncoder))
            val afterThrow = throwing.save("s4-40", 40, "라", pcm(100), 100)!!
            assertEquals("wav", afterThrow.format)
            assertFalse(File(dir, "clip-s4-40.m4a.part").exists())
        } finally { dir.deleteTree() }
    }

    @Test fun corruptIndexAndUnsafePathsAreIgnoredAndOrphansSwept() {
        val dir = tempDir()
        try {
            val outside = File(dir.parentFile, "escape.wav").apply { writeBytes(ByteArray(10)) }
            File(dir, DictationClipFormat.INDEX_NAME).writeText("not json")
            File(dir, "clip-old.wav").writeBytes(ByteArray(50))
            File(dir, "clip-s0-1.wav.part").writeBytes(ByteArray(5))
            val store = DictationClipRingStore(dir)
            assertEquals(0, store.summary().count)
            // A valid-looking entry whose path escapes the directory is dropped and never read.
            val escaped = JSONObject().put("version", 1).put("clips", JSONArray().put(JSONObject()
                .put("id", "s9-9").put("at_ms", 9).put("duration_ms", 9).put("text", "x").put("bytes", 10)
                .put("format", "wav").put("path", "../escape.wav")))
            File(dir, DictationClipFormat.INDEX_NAME).writeText(escaped.toString())
            assertEquals(0, store.summary().count)
            assertTrue(outside.isFile)

            assertNotNull(store.save("s1-5", 5, "새 문장", pcm(160), 160))
            assertFalse(File(dir, "clip-old.wav").exists())
            assertFalse(File(dir, "clip-s0-1.wav.part").exists())
            assertEquals(listOf("s1-5"), store.entries().map { it.id })
            assertTrue(outside.isFile)
            assertNull(store.save("../bad", 1, "x", pcm(160), 160))
            assertNull(store.save("bad id", 1, "x", pcm(160), 160))
            assertNull(store.save("s2-6", -1, "x", pcm(160), 160))
            assertNull(store.save("s2-6", 6, "x", pcm(160), 0))
        } finally { dir.deleteTree(); outsideDelete(dir) }
    }

    private fun outsideDelete(dir: File) { runCatching { File(dir.parentFile, "escape.wav").delete() } }

    @Test fun deleteAllRemovesClipsIndexAndLeftovers() {
        val dir = tempDir()
        try {
            val store = DictationClipRingStore(dir)
            store.save("s1-1", 1, "하나", pcm(160), 160)
            store.save("s2-2", 2, "둘", pcm(160), 160)
            File(dir, "clip-s3-3.wav.part").writeBytes(ByteArray(3))
            assertEquals(0, DictationClipRingStore(File(dir, "missing")).deleteAll())
            assertTrue(store.deleteAll() >= 3)
            assertEquals(0, store.summary().count)
            assertEquals(0L, store.summary().totalBytes)
            assertFalse(File(dir, DictationClipFormat.INDEX_NAME).exists())
            assertEquals(0, store.deleteAll())
        } finally { dir.deleteTree() }
    }

    @Test fun summaryJsonHasCountsAndNewestPathButNoAudioOrText() {
        val dir = tempDir()
        try {
            val store = DictationClipRingStore(dir)
            store.save("s4-123", 123, "비밀 문장", pcm(480), 480)
            val json = store.summary().toJson()
            assertEquals(1, json.getInt("count"))
            assertEquals(100, json.getInt("max"))
            assertEquals(44L + 960L, json.getLong("total_bytes"))
            assertEquals("clip-s4-123.wav", json.getString("latest_path"))
            assertFalse(json.getString("latest_path").contains('/'))
            assertEquals(123L, json.getLong("latest_at_ms"))
            assertEquals(30L, json.getLong("latest_duration_ms"))
            assertEquals("wav", json.getString("latest_format"))
            assertEquals("app_private_no_backup", json.getString("scope"))
            assertTrue(json.has("dropped")); assertTrue(json.has("failed"))
            assertTrue(json.has("skipped_filler")); assertTrue(json.has("skipped_nonspeech"))
            val text = json.toString()
            assertFalse(text.contains("비밀 문장"))
            for (key in listOf("audio", "pcm", "text", "samples")) assertFalse(key, json.has(key))
            val empty = DictationClipSummary.empty().toJson()
            assertEquals(0, empty.getInt("count"))
            assertTrue(empty.isNull("latest_path"))
        } finally { dir.deleteTree() }
    }

    @Test fun archiverSavesOnItsWorkerAndDropsWhenQueueIsFull() {
        val dir = tempDir()
        try {
            val store = DictationClipRingStore(dir)
            val archiver = DictationClipArchiver(store, maxPending = 1)
            val first = speech(1_920, seed = 11)
            archiver.offer("s1-100", 100, "첫 문장", first, first.size)
            // The worker counts a save after the clip is already visible in the store, so wait on the later of the two.
            waitUntil { archiver.saved == 1L }
            assertEquals(1, store.summary().count)
            assertEquals(0L, archiver.dropped)
            val meta = store.entries().single()
            assertEquals("s1-100", meta.id)
            assertEquals("첫 문장", meta.text)
            assertEquals(120L, meta.durationMs)
            archiver.close()
            archiver.offer("s2-200", 200, "닫힌 뒤", speech(1_920), 1_920)
            assertEquals(1, store.summary().count)

            // A full queue drops instead of blocking the capture worker.
            val gate = CountDownLatch(1)
            val pool = Executors.newSingleThreadExecutor { r -> Thread { gate.await(); r.run() } }
            try {
                val busy = DictationClipArchiver(store, maxPending = 1, executor = pool)
                val one = speech(1_920, seed = 21)
                val two = speech(1_920, seed = 22)
                val three = speech(1_920, seed = 23)
                busy.offer("s3-300", 300, "대기1", one, one.size)
                busy.offer("s4-400", 400, "대기2", two, two.size)
                busy.offer("s5-500", 500, "대기3", three, three.size)
                waitUntil { busy.dropped == 2L }
                gate.countDown()
                waitUntil { busy.saved == 1L }
                busy.close()
                assertEquals(0L, busy.failed)
                assertEquals(0L, busy.skippedFiller)
                assertEquals(0L, busy.skippedNonspeech)
            } finally { gate.countDown(); pool.shutdownNow() }

            // Failures are counted, never thrown to the caller.
            val failing = DictationClipArchiver(DictationClipRingStore(dir, encoders = listOf(
                DictationClipFormat.WAV to FakeEncoder(body = null))))
            val failClip = speech(1_920, seed = 31)
            failing.offer("s6-600", 600, "실패", failClip, failClip.size)
            waitUntil { failing.failed == 1L }
            failing.close()
        } finally { dir.deleteTree() }
    }

    /** Minimal pipeline harness copied from the reason counter test: synthetic frames, no Android. */
    private class Source : LocalPcmCapture.Source {
        val frames = ConcurrentLinkedQueue<Short>()
        override val needsRestart = false
        override fun restartAfterDiscontinuity() = false
        override fun activeDeviceId(): Int? = 1
        override fun read(buffer: ShortArray): Int {
            val sample = frames.poll() ?: return 0
            // A speech-like cycle whose first sample equals the polled amplitude, so the live stream and
            // the clip guard both see real oscillation rather than a constant frame.
            for (i in 0 until buffer.size) buffer[i] = (sample.toInt() * WAVE[i % WAVE.size] / 16_384).toShort()
            return buffer.size
        }
        private companion object {
            val WAVE = intArrayOf(16_384, 9_000, -7_000, 5_000, -11_000, 3_000, -8_000, 2_000)
        }
        override fun close() {}
    }

    /** A streaming engine that shows the value of the first frame it heard in this utterance. */
    private class Live : LiveWordStream {
        private var first = 0
        override fun begin(): Boolean { first = 0; return true }
        override fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?): OfflineDictationPipeline.Observation.Partial? {
            if (first != 0 || pcm[offset].toInt() == 0) return null
            first = pcm[offset].toInt()
            return OfflineDictationPipeline.Observation.Partial("live$first")
        }
        override val failed = false
        override fun reset() {}
    }

    private class Pipe(
        words: Boolean = false,
        private val write: (String) -> OfflineDictationResults.Write = { OfflineDictationResults.Write.INSERTED },
        private val decodeAs: () -> OfflineDictationPipeline.Observation = { OfflineDictationPipeline.Observation.Endpoint(
            "확정 문장", OfflineDictationResults.Evidence.CONFIRMED_REVIEW) },
        private val onClip: (String, Long, String, ShortArray, Int) -> Unit = { _, _, _, _, _ -> },
    ) : AutoCloseable {
        val rows = mutableListOf<String>()
        var lastSequence = -1L
        var lastSpokenAt = -1L
        val results = OfflineDictationResults({ _, sequence, spokenAt, text, _ ->
            lastSequence = sequence; lastSpokenAt = spokenAt; rows.add(text); write(text)
        })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        val source = Source()
        val finals = AtomicInteger()
        val graph = OfflineDictationPipeline(results, lifecycle, owner, source, { true },
            BoundedOfflineUtterance(object : BoundedOfflineUtterance.Detector {
                override fun speech(frame: ShortArray) = frame[0].toInt() != 0
                override fun reset() {}
            }, { _, _ -> decodeAs() }, null, liveStream = if (words) Live() else null, deferFinals = true),
            asynchronousCapture = true, asyncFinals = true,
            onFinalDone = { finals.incrementAndGet() }, onFinalClip = onClip)

        fun advanceUntil(done: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!done()) { check(System.nanoTime() < deadline); graph.advance(); Thread.sleep(1) }
        }
        fun sentence(value: Int) {
            repeat(10) { source.frames.add(value.toShort()) }
            repeat(32) { source.frames.add(0) }
        }
        override fun close() { graph.close() }
    }

    @Test fun pipelineHandsTheArchivedSentencePcmToTheClipHookOnly() {
        val clips = mutableListOf<Triple<String, Long, String>>()
        var pcmFirst = -1
        var pcmCount = -1
        val pipe = Pipe(onClip = { id, atMs, text, pcm, count ->
            clips += Triple(id, atMs, text); pcmFirst = pcm[0].toInt(); pcmCount = count
        })
        try {
            pipe.sentence(100)
            pipe.advanceUntil { pipe.finals.get() == 1 }
            assertEquals(listOf("확정 문장"), pipe.rows)
            assertEquals(1, clips.size)
            val (id, atMs, text) = clips.single()
            assertEquals("s${pipe.lastSequence}-${pipe.lastSpokenAt}", id)
            assertEquals(pipe.lastSpokenAt, atMs)
            assertEquals("확정 문장", text)
            assertEquals(4_800, pcmCount)
            assertEquals(100, pcmFirst)
        } finally { pipe.close() }

        // A refused archive write (duplicate) stores no clip.
        val rejected = mutableListOf<String>()
        val duplicate = Pipe(write = { OfflineDictationResults.Write.ALREADY_EXISTS }, onClip = { id, _, _, _, _ -> rejected += id })
        try {
            duplicate.sentence(101)
            duplicate.advanceUntil { duplicate.finals.get() == 1 }
            assertTrue(rejected.isEmpty())
        } finally { duplicate.close() }

        // A throwing clip hook is isolated: the sentence is still archived and the pipeline finishes.
        val thrown = Pipe(onClip = { _, _, _, _, _ -> throw IllegalStateException("clip worker broken") })
        try {
            thrown.sentence(102)
            thrown.advanceUntil { thrown.finals.get() == 1 }
            assertEquals(listOf("확정 문장"), thrown.rows)
        } finally { thrown.close() }

        // A sentence archived from its live words (null final decode) stores its clip with the live text.
        val liveClips = mutableListOf<String>()
        var livePcmFirst = -1
        val fromLive = Pipe(words = true, decodeAs = { OfflineDictationPipeline.Observation.Discard },
            onClip = { _, _, text, pcm, count -> liveClips += "$text:$count"; livePcmFirst = pcm[0].toInt() })
        try {
            fromLive.sentence(103)
            fromLive.advanceUntil { fromLive.finals.get() == 1 }
            assertEquals(listOf("live103"), fromLive.rows)
            assertEquals(listOf("live103:4800"), liveClips)
            assertEquals(103, livePcmFirst)
        } finally { fromLive.close() }
    }

    @Test fun pipelineStoresClipThroughTheRealArchiverAndStatusShowsOnlySummary() {
        val dir = tempDir()
        val archiver = DictationClipArchiver(DictationClipRingStore(dir), maxPending = 4)
        val pipe = Pipe(onClip = { id, atMs, text, pcm, count -> archiver.offer(id, atMs, text, pcm, count) })
        try {
            pipe.sentence(200)
            pipe.advanceUntil { pipe.finals.get() == 1 }
            waitUntil { archiver.saved == 1L }
            val store = DictationClipRingStore(dir)
            val meta = store.entries().single()
            assertEquals("s${pipe.lastSequence}-${pipe.lastSpokenAt}", meta.id)
            assertEquals(300L, meta.durationMs)
            assertEquals("확정 문장", meta.text)
            assertEquals("wav", meta.format)
            assertTrue(File(dir, meta.path).isFile)

            val report = DictationLiveReport.json(DictationLiveReport.Inputs(
                DictationLiveReport.Model(null, 1, 1, true), true, true, null, DictationBacklogMonitor.Level.KEEPING_UP,
                false, DictationLiveStats().also { it.start() }.snapshot(), emptyList(), 1, 2_000L, store.summary())) { 1L }
            val ring = report.getJSONObject("clip_ring")
            assertEquals(1, ring.getInt("count"))
            assertEquals(100, ring.getInt("max"))
            assertEquals(meta.bytes, ring.getLong("total_bytes"))
            assertEquals(meta.path, ring.getString("latest_path"))
            assertEquals("wav", ring.getString("latest_format"))
            val json = report.toString()
            assertFalse(json.contains("확정 문장"))
            assertFalse(ring.has("text"))
            assertEquals(1, store.summary().count)
            assertNotNull(store.entries().single().path)
            // The default report without a clip snapshot publishes a null clip_ring, not an empty fake.
            val noClips = DictationLiveReport.json(DictationLiveReport.Inputs(
                DictationLiveReport.Model(null, 1, 1, true), true, true, null, DictationBacklogMonitor.Level.KEEPING_UP,
                false, DictationLiveStats().snapshot(), null, 1, 2_000L)) { 1L }
            assertTrue(noClips.isNull("clip_ring"))
        } finally {
            pipe.close()
            archiver.close()
            dir.deleteTree()
        }
    }

    @Test fun guardSkipsFillerOnlyLinesAndKeepsEveryNormalSentence() {
        val clip = speech(4_800)
        for (filler in listOf("음", "- 음.", "어어", "음 어", "음, 어", "음, 어, 흠", "~아~", "흠...")) {
            assertEquals(filler, DictationClipSpeechGuard.Verdict.SKIP_FILLER,
                DictationClipSpeechGuard.evaluate(filler, clip, clip.size))
        }
        // Short replies and commands that DictationFillerFilter keeps are normal sentences, not filler.
        for (normal in listOf("네", "아니요", "좋아", "확인", "음 그리고 밥 먹었어", "확정 문장", "어제 뭐 했어?")) {
            assertEquals(normal, DictationClipSpeechGuard.Verdict.KEEP,
                DictationClipSpeechGuard.evaluate(normal, clip, clip.size))
        }
        // A normal sentence with silent audio is counted as non-speech, never as filler.
        assertEquals(DictationClipSpeechGuard.Verdict.SKIP_NONSPEECH,
            DictationClipSpeechGuard.evaluate("확정 문장", ShortArray(4_800), 4_800))
    }

    @Test fun guardKeepsWhisperAndSpeechAndSkipsSnoreHumSilenceAndShortClips() {
        val rate = DictationClipFormat.SAMPLE_RATE_HZ
        // Whispered speech at a low level, ordinary voiced speech, and a short valid reply (200 ms) are kept.
        val whisper = whisper(4_800)
        assertEquals(DictationClipSpeechGuard.Verdict.KEEP, DictationClipSpeechGuard.evaluate("오늘 회의", whisper, whisper.size))
        val voiced = speech(4_800)
        assertEquals(DictationClipSpeechGuard.Verdict.KEEP, DictationClipSpeechGuard.evaluate("확정 문장", voiced, voiced.size))
        val shortReply = speech(3_200, seed = 2)
        assertEquals(DictationClipSpeechGuard.Verdict.KEEP, DictationClipSpeechGuard.evaluate("네", shortReply, shortReply.size))
        // The guard reads the PCM only, it never rewrites it.
        val before = voiced.copyOf()
        DictationClipSpeechGuard.evaluate("확정 문장", voiced, voiced.size)
        assertTrue(before.contentEquals(voiced))

        // Low-frequency periodic sounds: a 75 Hz snore gated at 1.2 Hz, a steady 120 Hz hum, a 60 Hz tone.
        val snore = snore(19_200)
        assertEquals(DictationClipSpeechGuard.Verdict.SKIP_NONSPEECH, DictationClipSpeechGuard.evaluate("확정 문장", snore, snore.size))
        val hum = hum(16_000)
        assertEquals(DictationClipSpeechGuard.Verdict.SKIP_NONSPEECH, DictationClipSpeechGuard.evaluate("확정 문장", hum, hum.size))
        val lowTone = ShortArray(4_800) { (7_000 * sin(2 * PI * 60.0 * it / rate)).toInt().toShort() }
        assertEquals(DictationClipSpeechGuard.Verdict.SKIP_NONSPEECH, DictationClipSpeechGuard.evaluate("확정 문장", lowTone, lowTone.size))

        // Digital silence, near-silence and one 20 ms click inside a long clip carry too little speech.
        assertEquals(DictationClipSpeechGuard.Verdict.SKIP_NONSPEECH, DictationClipSpeechGuard.evaluate("확정 문장", ShortArray(4_800), 4_800))
        val quiet = ShortArray(4_800) { ((it % 7) - 3).toShort() }
        assertEquals(DictationClipSpeechGuard.Verdict.SKIP_NONSPEECH, DictationClipSpeechGuard.evaluate("확정 문장", quiet, quiet.size))
        val click = ShortArray(16_000)
        for (i in 0 until 320) click[i] = (9_000 * sin(2 * PI * 2_000.0 * i / rate)).toInt().toShort()
        assertEquals(DictationClipSpeechGuard.Verdict.SKIP_NONSPEECH, DictationClipSpeechGuard.evaluate("확정 문장", click, click.size))

        // Shorter than the 100 ms utterance floor: skipped even when it is loud and speech-like.
        val blip = speech(1_280)
        assertEquals(DictationClipSpeechGuard.Verdict.SKIP_NONSPEECH, DictationClipSpeechGuard.evaluate("확정 문장", blip, blip.size))
        // Invalid count or sample rate is non-speech, never an exception.
        assertEquals(DictationClipSpeechGuard.Verdict.SKIP_NONSPEECH, DictationClipSpeechGuard.evaluate("확정 문장", speech(160), 0))
        assertEquals(DictationClipSpeechGuard.Verdict.SKIP_NONSPEECH, DictationClipSpeechGuard.evaluate("확정 문장", speech(160), 5_000))
        assertEquals(DictationClipSpeechGuard.Verdict.SKIP_NONSPEECH, DictationClipSpeechGuard.evaluate("확정 문장", speech(160), 160, 0))
        // Blank text is not filler: the acoustic test decides (speech kept, silence non-speech).
        assertEquals(DictationClipSpeechGuard.Verdict.KEEP, DictationClipSpeechGuard.evaluate("", voiced, voiced.size))
        assertEquals(DictationClipSpeechGuard.Verdict.SKIP_NONSPEECH, DictationClipSpeechGuard.evaluate("  ", ShortArray(4_800), 4_800))
    }

    @Test fun guardRemovesDcIgnoresAOnePopAndDoesNotLetSilencePaddingDiluteAWhisper() {
        // A phone microphone DC bias on a whisper must not read as a low tone.
        val biased = whisper(4_800, amplitude = 1_200.0).map { (it + 3_000).coerceIn(-32768, 32767).toShort() }.toShortArray()
        assertEquals(DictationClipSpeechGuard.Verdict.KEEP, DictationClipSpeechGuard.evaluate("조용히 말해", biased, biased.size))
        // The same bias on a constant signal carries no speech at all.
        val constant = ShortArray(4_800) { 3_000.toShort() }
        assertEquals(DictationClipSpeechGuard.Verdict.SKIP_NONSPEECH, DictationClipSpeechGuard.evaluate("확정 문장", constant, constant.size))

        // One 20 ms plosive or pop in the middle of a whisper must not push the whisper body under the active floor.
        val popped = whisper(24_000, amplitude = 1_200.0)
        for (i in 12_000 until 12_320) popped[i] = (12_000 * sin(2 * PI * 2_000.0 * i / DictationClipFormat.SAMPLE_RATE_HZ)).toInt().toShort()
        assertEquals(DictationClipSpeechGuard.Verdict.KEEP, DictationClipSpeechGuard.evaluate("조용히 말해", popped, popped.size))

        // A quiet whisper with long silence padding around it: whole-clip RMS is below -60 dBFS, its loud frames are not.
        val padded = ShortArray(16_000)
        val body = whisper(6_400, amplitude = 60.0)
        body.copyInto(padded, 2_000)
        assertEquals(DictationClipSpeechGuard.Verdict.KEEP, DictationClipSpeechGuard.evaluate("조용히 말해", padded, padded.size))
    }

    @Test fun guardKeepsSpeechFramesSurroundedByLongSilences() {
        // 50 frames (1 s) with only 5 speech frames (100 ms) and 45 frames of digital silence: a percentile
        // over all frames would be zero here, so the reference comes from candidate frames only.
        val leading = ShortArray(50 * 320)
        syllable(5 * 320).copyInto(leading, 0)
        assertEquals(DictationClipSpeechGuard.Verdict.KEEP, DictationClipSpeechGuard.evaluate("천천히 말했어", leading, leading.size))

        // The 64-frame utterance model: 10 lead frames, 5 speech frames split by 10 quiet frames each, tail silence.
        val sparse = ShortArray(64 * 320)
        for (k in 0 until 5) syllable(320, amplitude = 5_000.0 + 250.0 * k).copyInto(sparse, (12 + 11 * k) * 320)
        assertEquals(DictationClipSpeechGuard.Verdict.KEEP, DictationClipSpeechGuard.evaluate("중간에 멈칫한 문장", sparse, sparse.size))

        // Less than 60 ms of speech is still non-speech.
        val tooFew = ShortArray(50 * 320)
        syllable(2 * 320).copyInto(tooFew, 0)
        assertEquals(DictationClipSpeechGuard.Verdict.SKIP_NONSPEECH, DictationClipSpeechGuard.evaluate("확정 문장", tooFew, tooFew.size))
    }

    @Test fun archiverCountsSkippedFillerAndNonspeechWithoutTouchingTheQueueOrStoredClips() {
        val dir = tempDir()
        try {
            val store = DictationClipRingStore(dir)
            val archiver = DictationClipArchiver(store, maxPending = 1)
            val fillerBefore = DictationClipTelemetry.skippedFiller.get()
            val nonspeechBefore = DictationClipTelemetry.skippedNonspeech.get()
            val clip = speech(4_800)
            archiver.offer("s1-100", 100, "음", clip, clip.size)
            archiver.offer("s2-200", 200, "음, 어, 흠", clip, clip.size)
            val snore = snore(19_200)
            archiver.offer("s3-300", 300, "확정 문장", snore, snore.size)
            archiver.offer("s4-400", 400, "확정 문장", ShortArray(4_800), 4_800)
            assertEquals(2L, archiver.skippedFiller)
            assertEquals(2L, archiver.skippedNonspeech)
            assertEquals(fillerBefore + 2, DictationClipTelemetry.skippedFiller.get())
            assertEquals(nonspeechBefore + 2, DictationClipTelemetry.skippedNonspeech.get())
            assertEquals(0L, archiver.saved)
            assertEquals(0L, archiver.dropped)
            assertEquals(0L, archiver.failed)
            assertEquals(0, store.summary().count)
            // Skipped offers never took the single queue slot: the next real sentence still saves.
            val good = speech(4_800, seed = 5)
            archiver.offer("s5-500", 500, "확정 문장", good, good.size)
            waitUntil { archiver.saved == 1L }
            assertEquals(listOf("s5-500"), store.entries().map { it.id })
            val summary = store.summary().copy(
                skippedFiller = DictationClipTelemetry.skippedFiller.get(),
                skippedNonspeech = DictationClipTelemetry.skippedNonspeech.get())
            assertEquals(fillerBefore + 2, summary.toJson().getLong("skipped_filler"))
            assertEquals(nonspeechBefore + 2, summary.toJson().getLong("skipped_nonspeech"))
            assertEquals(1, summary.toJson().getInt("count"))
            archiver.close()
        } finally { dir.deleteTree() }
    }

    @Test fun aThrowingGuardKeepsTheClipAndNeverReachesTheCaller() {
        val dir = tempDir()
        try {
            val store = DictationClipRingStore(dir)
            val archiver = DictationClipArchiver(store, guard = { _, _, _ -> throw IllegalStateException("guard broken") })
            val clip = speech(4_800)
            archiver.offer("s1-1", 1, "확정 문장", clip, clip.size)
            waitUntil { archiver.saved == 1L }
            assertEquals(1, store.summary().count)
            assertEquals(0L, archiver.skippedFiller)
            assertEquals(0L, archiver.skippedNonspeech)
            archiver.close()
        } finally { dir.deleteTree() }
    }
}
