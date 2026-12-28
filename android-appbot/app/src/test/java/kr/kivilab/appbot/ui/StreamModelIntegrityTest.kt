package kr.kivilab.appbot.ui

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class StreamModelIntegrityTest {
    private val contents = listOf("encoder", "decoder", "joiner", "tokens")
    private val models = contents.map { text ->
        val bytes = text.toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        OfflineWhisperSession.Model(bytes.size.toLong(), hash)
    }

    private fun path(root: Path, i: Int) = root.resolve(models[i].sha256 + ".model")
    private fun withModels(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("stream-model-proof")
        try {
            contents.forEachIndexed { i, text -> Files.write(path(root, i), text.toByteArray()) }
            block(root)
        } finally {
            // The test itself creates these four known names and optional replacement.
            Files.list(root).use { paths -> paths.forEach { Files.deleteIfExists(it) } }
            Files.deleteIfExists(root)
        }
    }

    @Test fun onlyCompleteVerifiedFilesReachNativeCreation() = withModels { root ->
        val gate = StreamModelIntegrity()
        var creates = 0
        assertEquals(StreamModelIntegrity.FilesState.VERIFIED, gate.filesState(root, models))
        assertEquals(42, gate.createVerified(root, models, { paths ->
            creates++
            assertEquals(models.indices.map { path(root, it) }, paths)
            42
        }, { fail("unchanged files must not be discarded") }))
        assertEquals(1, creates)
        Files.delete(path(root, 2))
        assertNull(gate.createVerified(root, models, { creates++; 43 }, { fail() }))
        assertEquals(1, creates)
    }

    @Test fun equalLengthCorruptionAndRestoredMtimeInvalidateProof() = withModels { root ->
        val gate = StreamModelIntegrity()
        assertEquals(StreamModelIntegrity.FilesState.VERIFIED, gate.filesState(root, models))
        val file = path(root, 0)
        val modified = Files.getLastModifiedTime(file)
        // Ensure filesystem time granularity does not hide a real changed ctime.
        Thread.sleep(20)
        Files.write(file, "ENCODER".toByteArray())
        Files.setLastModifiedTime(file, modified)
        assertEquals(StreamModelIntegrity.FilesState.INVALID_OR_MISSING, gate.filesState(root, models))
        assertNull(gate.createVerified(root, models, { fail("corrupt model reached native"); 1 }, { fail() }))
    }

    @Test fun staleDifferentDigestCannotSubstituteForPinnedFile() = withModels { root ->
        val gate = StreamModelIntegrity()
        assertEquals(StreamModelIntegrity.FilesState.VERIFIED, gate.filesState(root, models))
        Files.move(path(root, 0), root.resolve("old-version.model"), REPLACE_EXISTING)
        assertNull(gate.createVerified(root, models, { fail("stale model reached native"); 1 }, { fail() }))
    }

    @Test fun exactBytesAtSymlinkAreNotApprovedFiles() = withModels { root ->
        val gate = StreamModelIntegrity()
        assertEquals(StreamModelIntegrity.FilesState.VERIFIED, gate.filesState(root, models))
        val relocated = root.resolve("replacement")
        Files.move(path(root, 0), relocated)
        Files.createSymbolicLink(path(root, 0), relocated)
        assertEquals(StreamModelIntegrity.FilesState.INVALID_OR_MISSING, gate.filesState(root, models))
        assertNull(gate.createVerified(root, models, { fail("symlink reached native"); 1 }, { fail() }))
    }

    @Test fun replacementBetweenFileChecksNeverReachesCreate() = withModels { root ->
        val gate = StreamModelIntegrity { dir, model ->
            val verified = OfflineWhisperSession.verifiedModelPath(dir, model) { true }
            if (model == models.last()) {
                val replacement = root.resolve("replacement")
                Files.write(replacement, contents[0].toByteArray())
                Files.move(replacement, path(root, 0), REPLACE_EXISTING)
            }
            verified
        }
        assertNull(gate.createVerified(root, models, { fail("replaced file reached native"); 1 }, { fail() }))
    }

    @Test fun weakFileIdentityNeverReachesNativeEvenWithFreshCorrectDigests() = withModels { root ->
        for (gate in listOf(
            StreamModelIntegrity(fileKey = { null }),
            StreamModelIntegrity(readChangedTime = { null }),
        )) {
            // Files can be evaluated truthfully, but a native path load is not safe.
            assertEquals(StreamModelIntegrity.FilesState.VERIFIED_IDENTITY_UNAVAILABLE, gate.filesState(root, models))
            assertNull(gate.createVerified(root, models, { fail("unbound model path reached native"); 1 }, { fail() }))
            Files.write(path(root, 0), "ENCODER".toByteArray())
            assertEquals(StreamModelIntegrity.FilesState.INVALID_OR_MISSING, gate.filesState(root, models))
            Files.write(path(root, 0), contents[0].toByteArray())
        }
    }

    @Test fun replacementDuringCreateDiscardsHandleAndNeverPublishesReadiness() = withModels { root ->
        val gate = StreamModelIntegrity()
        var discarded = 0
        val handle = gate.createVerified(root, models, {
            val replacement = root.resolve("replacement")
            Files.write(replacement, contents[0].toByteArray())
            Files.move(replacement, path(root, 0), REPLACE_EXISTING)
            42
        }, { discarded = it })
        assertNull(handle)
        assertEquals(42, discarded)
    }

    private fun speakerFixture(root: Path): Pair<OfflineWhisperSession.Model, java.net.URI> {
        val bytes = "campplus-fixture".toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val model = OfflineWhisperSession.Model(bytes.size.toLong(), digest)
        Files.write(root.resolve(digest + ".model"), bytes)
        return model to java.net.URI("https://huggingface.co/synthetic-proof-only")
    }

    @Test fun optionalGroupsAreIndependentAndOnlyCorruptBytesAreMissing() = withModels { root ->
        val speaker = speakerFixture(root)
        val words = StreamModelIntegrity()
        val voice = StreamModelIntegrity()
        val voicePath = root.resolve(speaker.first.sha256 + ".model")
        val wordsFiles = models.map { it to java.net.URI("https://huggingface.co/synthetic-proof-only") }
        assertEquals(StreamModelIntegrity.FilesState.VERIFIED, words.filesState(root, models))
        assertEquals(StreamModelIntegrity.FilesState.VERIFIED, voice.filesState(root, listOf(speaker.first)))
        val original = Files.getLastModifiedTime(voicePath)
        Thread.sleep(20)
        Files.write(voicePath, "CAMPPLUS-FIXTURE".toByteArray())
        Files.setLastModifiedTime(voicePath, original)
        val bad = voice.filesState(root, listOf(speaker.first))
        assertEquals(StreamModelIntegrity.FilesState.INVALID_OR_MISSING, bad)
        assertEquals(listOf(speaker), missingLiveFiles(root, listOf(speaker), bad))
        val good = words.filesState(root, models)
        assertTrue(missingLiveFiles(root, wordsFiles, good).isEmpty())
        assertEquals(7, words.createVerified(root, models, { 7 }, { fail() }))
        assertNull(voice.createVerified(root, listOf(speaker.first), { fail("corrupt speaker reached native"); 1 }, { fail() }))
        // A corrupt word file likewise cannot mark all four for unnecessary download.
        Files.write(path(root, 0), "ENCODER".toByteArray())
        assertEquals(listOf(wordsFiles.first()), missingLiveFiles(root, wordsFiles, words.filesState(root, models)))
    }

    @Test fun weakSpeakerIdentityDoesNotBecomeDownloadOrNativeReadiness() = withModels { root ->
        val speaker = speakerFixture(root)
        for (gate in listOf(StreamModelIntegrity(fileKey = { null }), StreamModelIntegrity(readChangedTime = { null }))) {
            val state = gate.filesState(root, listOf(speaker.first))
            assertEquals(StreamModelIntegrity.FilesState.VERIFIED_IDENTITY_UNAVAILABLE, state)
            assertTrue(missingLiveFiles(root, listOf(speaker), state).isEmpty())
            assertNull(gate.createVerified(root, listOf(speaker.first), { fail("unbound speaker reached native"); 1 }, { fail() }))
        }
    }

    @Test fun replacementDuringSpeakerCreateDiscardsOnlyItsHandle() = withModels { root ->
        val speaker = speakerFixture(root)
        val path = root.resolve(speaker.first.sha256 + ".model")
        val gate = StreamModelIntegrity()
        var discarded = 0
        assertNull(gate.createVerified(root, listOf(speaker.first), {
            val replacement = root.resolve("replacement-speaker")
            Files.write(replacement, "campplus-fixture".toByteArray())
            Files.move(replacement, path, REPLACE_EXISTING)
            19
        }, { discarded = it }))
        assertEquals(19, discarded)
        assertEquals(23, StreamModelIntegrity().createVerified(root, models, { 23 }, { fail() }))
    }
}
