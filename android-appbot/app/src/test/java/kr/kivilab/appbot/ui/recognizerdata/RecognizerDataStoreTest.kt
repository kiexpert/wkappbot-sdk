package kr.kivilab.appbot.ui.recognizerdata

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.Signature

class RecognizerDataStoreTest {
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val other = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private fun manifest(version: Long, data: ByteArray, api: Int = 2, kind: Kind = Kind.LEXICON) =
        Manifest(version, 1, api, listOf(Entry(kind, data.size.toLong(), sha256(data))))
    private fun sign(m: Manifest, wrong: Boolean = false) = Signature.getInstance("SHA256withECDSA").run {
        initSign(if (wrong) other.private else keys.private); update(m.canonical()); sign()
    }
    private fun store(root: Path, cap: Long = 200_000, crash: (String) -> Unit = {}) =
        RecognizerDataStore(root, ManifestTrust(keys.public, 1, 2, setOf(Kind.LEXICON,Kind.TUNING), 100_000),
            { _, file -> Files.readAllBytes(file).firstOrNull() == 1.toByte() }, cap, 0, crash, validateBundle = { m, _ -> m.entries.none { it.kind == Kind.RANK15_BANK || it.kind == Kind.RANK15_INDEX } })
    private val a = byteArrayOf(1,2,3)
    private val b = byteArrayOf(1,3,4)
    private fun temp(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("recognizer-data-test")
        try { block(root) } finally { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    @Test fun updateAndRollbackMonotonicOnlyBetweenSessions() = temp { root ->
        val m1 = manifest(1,a); val s1 = sign(m1)
        val m2 = manifest(2,b); val s2 = sign(m2)
        store(root).use { s ->
            assertCommitted(s.stage(m1,s1) { a.inputStream() })
            s.acquire().use { old -> assertEquals(0L,old.version); assertRejected(s.activate(m1,s1)) }
            assertCommitted(s.activate(m1,s1))
            s.acquire().use { old ->
                assertEquals(1L,old.version)
                assertCommitted(s.stage(m2,s2) { b.inputStream() })
                assertRejected(s.activate(m2,s2)); assertRejected(s.rollback(null,null))
                assertEquals(1L,old.version)
            }
            assertCommitted(s.activate(m2,s2))
            s.acquire().use { assertEquals(2L,it.version) }
            assertCommitted(s.rollback(m1,s1))
            assertEquals(RecognizerDataStore.State(1,0,2),s.current())
            assertRejected(s.activate(m2,s2))
            assertRejected(s.stage(m2,s2) { b.inputStream() })
            assertCommitted(s.rollback(null,null))
            assertEquals(RecognizerDataStore.State(0,0,2),s.current())
        }
    }
    @Test fun rejectsBadSignatureIncompatibleHashSizeAndContent() = temp { root ->
        val m = manifest(1,a); val incompatible = manifest(1,a,api=3)
        store(root).use { s ->
            assertRejected(s.stage(m,sign(m,true)) { error("must not open") })
            assertRejected(s.stage(incompatible,sign(incompatible)) { error("must not open") })
            val model = manifest(1,a,kind=Kind.ASR)
            assertRejected(s.stage(model,sign(model)) { error("must not open") })
            assertRejected(s.stage(m,sign(m)) { b.inputStream() })
            assertRejected(s.stage(m,sign(m)) { byteArrayOf(1).inputStream() })
            assertRejected(s.stage(m,sign(m)) { byteArrayOf(1,2,3,4).inputStream() })
            val bad = byteArrayOf(0,2,3); val validHashBadContent = manifest(1,bad)
            assertRejected(s.stage(validHashBadContent,sign(validHashBadContent)) { bad.inputStream() })
            assertEquals(RecognizerDataStore.State(),s.current())
        }
    }
    @Test fun stagedOrphanCannotActivateWithoutExactSignedManifest() = temp { root ->
        val m = manifest(1,a); val sig = sign(m)
        store(root,crash={ if(it=="after_package_rename") error("simulated interruption") }).use { s ->
            assertCommitted(s.stage(m,sig) { a.inputStream() })
            assertEquals(0L,s.current().active)
        }
        store(root).use { s ->
            assertRejected(s.activate(m,sign(m,true)))
            assertCommitted(s.activate(m,sig))
            assertEquals(1L,s.current().active)
        }
    }
    @Test fun powerCutBeforeStateRenameKeepsOldAndAfterKeepsNew() = temp { root ->
        val m = manifest(1,a); val sig = sign(m)
        store(root,crash={ if(it=="before_state_rename") error("simulated interruption") }).use { s ->
            assertCommitted(s.stage(m,sig) { a.inputStream() }); assertRejected(s.activate(m,sig))
        }
        store(root,crash={ if(it=="after_state_rename") error("simulated interruption") }).use { s ->
            assertEquals(0L,s.current().active); assertCommitted(s.activate(m,sig))
        }
        store(root).use { s -> assertEquals(1L,s.current().active); s.acquire().use { assertEquals(1L,it.version) } }
    }
    @Test fun tamperedActiveFallsBackWithoutDowngradingHighWater() = temp { root ->
        val m = manifest(1,a); val sig = sign(m)
        store(root).use { s ->
            assertCommitted(s.stage(m,sig) { a.inputStream() }); assertCommitted(s.activate(m,sig))
            Files.write(root.resolve("v1/lexicon.sqlite"),b)
            s.acquire().use { assertEquals(0L,it.version) }
            assertEquals(1L,s.current().highest)
            assertRejected(s.stage(m,sig){a.inputStream()})
        }
    }
    @Test fun diskAndExclusiveStoreLocksAndMissingSetGuard() = temp { root ->
        val m = manifest(1,a); val sig = sign(m)
        store(root,cap=4096).use { s ->
            assertRejected(s.stage(m,sig){error("must not open")})
            assertTrue(runCatching { store(root).close() }.isFailure)
        }
        val stream = manifest(1,a,kind=Kind.STREAM_ENCODER)
        val trust = ManifestTrust(keys.public,1,2,Kind.entries.toSet(),10000)
        assertFalse(trust.verify(stream,sign(stream)))
        assertEquals(m,Manifest.parse(m.canonical()))
        assertTrue(runCatching{ Manifest.parse(m.canonical()+byteArrayOf(0)) }.isFailure)
    }
    @Test fun beforePackageRenameLeavesNoActivatablePackage() = temp { root ->
        val m = manifest(1,a); val sig = sign(m)
        store(root,crash={ if(it=="before_package_rename") error("simulated interruption") }).use { s ->
            assertRejected(s.stage(m,sig){a.inputStream()}); assertRejected(s.activate(m,sig))
            assertFalse(Files.exists(root.resolve("v1")))
        }
    }
    @Test fun missingStateNeverResetsHighestEvenAfterPrune() = temp { root ->
        val m1=manifest(1,a);val m2=manifest(2,b);val s1=sign(m1);val s2=sign(m2)
        store(root).use { s ->
            assertCommitted(s.stage(m1,s1){a.inputStream()});assertCommitted(s.activate(m1,s1))
            assertCommitted(s.stage(m2,s2){b.inputStream()});assertCommitted(s.activate(m2,s2))
        }
        Files.delete(root.resolve("active.bin"))
        assertTrue(runCatching { store(root).close() }.isFailure)
        assertFalse(Files.exists(root.resolve("active.bin")))
        // Even deleting all data dirs does not remove the durable initialization marker.
        for(v in listOf("v1","v2")) Files.walk(root.resolve(v)).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        assertTrue(runCatching { store(root).close() }.isFailure)
    }

    @Test fun symlinkAncestorNeverCreatesExternalChildAndStateSymlinkRejected() = temp { root ->
        val outside = Files.createDirectory(root.resolve("outside"))
        val link = Files.createSymbolicLink(root.resolve("link"),outside)
        assertTrue(runCatching { store(link.resolve("child")).close() }.isFailure)
        assertFalse(Files.exists(outside.resolve("child")))
        val own=Files.createDirectory(root.resolve("own"))
        store(own).close()
        val external=Files.write(outside.resolve("external.bin"),ByteArray(24))
        Files.delete(own.resolve("active.bin"));Files.createSymbolicLink(own.resolve("active.bin"),external)
        assertTrue(runCatching { store(own).close() }.isFailure)
        assertArrayEquals(ByteArray(24),Files.readAllBytes(external))
    }

    @Test fun postRenameBeforeFsyncReportsCommittedButDurabilityUnknown() = temp { root ->
        val m=manifest(1,a);val sig=sign(m)
        store(root,crash={ if(it=="after_package_rename_before_fsync"||it=="after_state_rename_before_fsync") error("simulated interruption") }).use { s ->
            assertEquals(RecognizerDataStore.Mutation.COMMITTED_DURABILITY_UNCONFIRMED,s.stage(m,sig){a.inputStream()})
            assertEquals(0L,s.current().active)
            assertEquals(RecognizerDataStore.Mutation.COMMITTED_DURABILITY_UNCONFIRMED,s.activate(m,sig))
            assertEquals(1L,s.current().active)
        }
        store(root).use { s -> assertEquals(1L,s.current().active) }
    }

    @Test fun pruneRetainsActivePreviousStagedAndUnknownAndCannotRunWhileLeased() = temp { root ->
        store(root).use { s ->
            for(v in 1L..4L) {
                val data=byteArrayOf(1,v.toByte());val m=manifest(v,data);val sig=sign(m)
                assertCommitted(s.stage(m,sig){data.inputStream()})
                if(v<=3L) assertCommitted(s.activate(m,sig))
            }
            val unknown=Files.createDirectory(root.resolve("v999"))
            s.acquire().use { assertTrue(runCatching { s.pruneObsolete() }.isFailure) }
            assertEquals(1,s.pruneObsolete())
            assertFalse(Files.exists(root.resolve("v1")))
            for(v in listOf("v2","v3","v4","v999"))assertTrue(Files.exists(root.resolve(v)))
            assertTrue(Files.isDirectory(unknown));assertEquals(3L,s.current().highest)
        }
    }

    @Test fun zeroFilledOrBitFlippedOrLegacyStateNeverResetsHighest() = temp { root ->
        val own=Files.createDirectory(root.resolve("own"))
        val m1=manifest(1,a);val m2=manifest(2,b);val s1=sign(m1);val s2=sign(m2)
        store(own).use { s ->
            assertCommitted(s.stage(m1,s1){a.inputStream()});assertCommitted(s.activate(m1,s1))
            assertCommitted(s.stage(m2,s2){b.inputStream()});assertCommitted(s.activate(m2,s2))
        }
        val state=own.resolve("active.bin");val pristine=Files.readAllBytes(state)
        assertEquals(64,pristine.size)
        val flips=pristine.copyOf();flips[31]=(flips[31].toInt() xor 1).toByte()
        val magicFlip=pristine.copyOf();magicFlip[0]=(magicFlip[0].toInt() xor 1).toByte()
        for(corrupt in listOf(ByteArray(64),flips,magicFlip,ByteArray(24),pristine.copyOf(40))){
            Files.write(state,corrupt)
            assertTrue(runCatching { store(own).close() }.isFailure)
            assertArrayEquals(corrupt,Files.readAllBytes(state))
        }
        // Restoration here is test instrumentation; product never repairs a state
        // from an untrusted copy or lowers its high-water.
        Files.write(state,pristine)
        store(own).use { s -> assertEquals(2L,s.current().highest); assertRejected(s.activate(m1,s1)) }
    }

    @Test fun safeRootCreationForcesParentBeforeAnyBootstrapAndRetriesEmptyRoot() = temp { root ->
        for (fault in listOf("before_parent_fsync","after_parent_fsync")) {
            val failed = root.resolve(fault)
            assertTrue(runCatching { store(failed,crash={ if(it==fault)error("simulated force-boundary interruption") }).close() }.isFailure)
            assertFalse(Files.exists(failed.resolve(".initialized-v3")))
            assertFalse(Files.exists(failed.resolve("active.bin")))
        }
        val child=root.resolve("before_parent_fsync")
        assertTrue(Files.isDirectory(child))
        assertFalse(Files.exists(child.resolve(".initialized-v3")))
        assertFalse(Files.exists(child.resolve("active.bin")))
        val phases=mutableListOf<String>()
        store(child,crash={ phase ->
            if(phase.endsWith("parent_fsync")){
                phases.add(phase)
                assertFalse(Files.exists(child.resolve(".initialized-v3")))
                assertFalse(Files.exists(child.resolve("active.bin")))
            }
        }).use { s -> assertEquals(0L,s.current().highest) }
        assertEquals(listOf("before_parent_fsync","after_parent_fsync"),phases)
        assertTrue(Files.exists(child.resolve(".initialized-v3")))
    }

    @Test fun cancelledOrFatalStageIsNotReportedAsOrdinaryReject() = temp { root ->
        val m=manifest(1,a);val sig=sign(m)
        store(root).use { s ->
            for(failure in listOf(java.util.concurrent.CancellationException("cancel"),AssertionError("fatal"))) {
                assertSame(failure,runCatching { s.stage(m,sig){throw failure} }.exceptionOrNull())
                assertEquals(0L,s.current().active)
                assertFalse(Files.exists(root.resolve("v1")))
            }
            assertCommitted(s.stage(m,sig){a.inputStream()})
        }
    }

    @Test fun constructionFailureReleasesAcquiredLockAndRethrowsOriginal() = temp { root ->
        val failures = listOf(AssertionError("fatal"), java.util.concurrent.CancellationException("cancel"),
            java.nio.channels.FileLockInterruptionException(), java.io.InterruptedIOException("interrupted"))
        for ((i,failure) in failures.withIndex()) {
            val child=root.resolve("fixture$i")
            val thrown=runCatching { store(child,crash={ if(it=="after_store_lock_before_initialize")throw failure }).close() }.exceptionOrNull()
            assertSame(failure,thrown)
            assertFalse(Files.exists(child.resolve(".initialized-v3")))
            // Separate actual FileChannel must be able to claim the same lock.
            java.nio.channels.FileChannel.open(child.resolve(".store-lock"),java.nio.file.StandardOpenOption.WRITE).use { channel ->
                checkNotNull(channel.tryLock()).use { assertTrue(it.isValid) }
            }
            store(child).use { assertEquals(0L,it.current().highest) }
        }
    }

}

internal fun assertCommitted(result: RecognizerDataStore.Mutation) = assertEquals(RecognizerDataStore.Mutation.COMMITTED,result)
internal fun assertRejected(result: RecognizerDataStore.Mutation) = assertEquals(RecognizerDataStore.Mutation.REJECTED,result)
