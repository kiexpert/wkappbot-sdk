package kr.kivilab.appbot

import android.content.Context
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Keeps what is queued in the AI mailbox across a restart or an update of the app, in private storage that no backup copies. */
internal object AiMailboxFile {
    private const val NAME = "ai-mailbox.json"
    private const val MAX_BYTES = 4L * 1024 * 1024
    private const val SETTLE_MS = 200L
    private val opened = AtomicBoolean(false)

    fun open(ctx: Context) {
        if (!opened.compareAndSet(false, true)) return
        runCatching { attach(AiNotificationTools.mailbox, File((ctx.applicationContext ?: ctx).noBackupFilesDir, NAME)) }
    }

    /** Loads [file] into [box], then writes the box back a moment after each change; several quick changes are one write. */
    internal fun attach(box: AiMailbox, file: File, wall: () -> Long = System::currentTimeMillis): () -> Unit {
        if (file.isFile && file.length() <= MAX_BYTES) runCatching { box.restore(file.readText(), wall()) }
        val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "appbot-ai-mailbox").apply { isDaemon = true } }
        val waiting = AtomicBoolean(false)
        val write = {
            waiting.set(false)
            runCatching {
                val next = File(file.path + ".new")
                next.writeText(box.snapshot(wall()))
                check(next.renameTo(file)) // the old file stays whole until the new one is complete
            }
            Unit
        }
        box.onChange = { if (waiting.compareAndSet(false, true)) worker.schedule(write, SETTLE_MS, TimeUnit.MILLISECONDS) }
        return write
    }
}
