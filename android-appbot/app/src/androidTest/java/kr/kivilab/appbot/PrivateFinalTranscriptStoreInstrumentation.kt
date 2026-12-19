package kr.kivilab.appbot

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import java.nio.file.Files

/**
 * Synthetic emulator probe. Select this class as the instrumentation runner in a disposable
 * variant. It uses its own no-backup subdirectory and never opens a user transcript archive.
 */
class PrivateFinalTranscriptStoreInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        var passed = false
        try {
            verifyPersistence()
            passed = true
        } finally {
            finish(if (passed) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
                putString("stream", if (passed) "PASS: private text persistence, latest nine and deletion" else "FAIL: private text persistence fixture")
            })
        }
    }

    private fun verifyPersistence() {
        val realContext = targetContext
        val parent = realContext.noBackupFilesDir.canonicalFile
        val fixtureDir = Files.createTempDirectory(parent.toPath(), "transcript-proof-").toFile()
        val context = object : ContextWrapper(realContext) {
            override fun getNoBackupFilesDir() = fixtureDir
        }
        try {
            check(fixtureDir.parentFile.canonicalFile == parent)
            val first = PrivateFinalTranscriptStore.open(context).use { db ->
                val first = db.beginSession(100)
                for (sequence in 1L..12L) {
                    // Deliberately reversed clock; latest-nine is by durable append order.
                    check(db.append(FinalTranscriptStore.Final(first, sequence, 100 - sequence, "fixture-$sequence")))
                }
                check(!db.append(FinalTranscriptStore.Final(first, 1, 999, "duplicate")))
                check(db.recentFinals(9).map { it.sequence } == (12L downTo 4L).toList())
                check(db.recentFinals(13).size == 12)
                first
            }
            val second = PrivateFinalTranscriptStore.open(context).use { db ->
                check(db.recentFinals(20).map { it.text } == (12L downTo 1L).map { "fixture-$it" })
                val second = db.beginSession(10)
                check(second.id > first.id)
                check(db.append(FinalTranscriptStore.Final(second, 3, 11, "second-3")))
                check(db.append(FinalTranscriptStore.Final(second, 1, 12, "second-1")))
                check(db.recentFinals(1).single().text == "second-1")
                db.deleteSession(first.id)
                check(db.recentFinals(20).map { it.session } == listOf(second, second))
                check(runCatching {
                    db.append(FinalTranscriptStore.Final(first, 13, 500, "late"))
                }.isFailure)
                db.deleteAll()
                check(db.recentFinals(9).isEmpty())
                second
            }
            PrivateFinalTranscriptStore.open(context).use { db ->
                check(db.recentFinals(9).isEmpty())
                check(db.beginSession(20).id > second.id)
            }
        } finally {
            check(fixtureDir.deleteRecursively())
        }
    }
}
