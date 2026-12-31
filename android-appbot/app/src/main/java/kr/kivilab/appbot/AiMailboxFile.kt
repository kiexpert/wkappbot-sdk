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
    @Volatile private var durableWriter:(()->Boolean)?=null

    fun open(ctx: Context) {
        if (!opened.compareAndSet(false, true)) return
        runCatching { durableWriter=attachWriter(AiNotificationTools.mailbox, File((ctx.applicationContext ?: ctx).noBackupFilesDir, NAME)) }
    }

    /** Watch ingress waits for this private file commit before acknowledging the gateway. */
    fun flushNow():Boolean=durableWriter?.invoke()==true

    /** Loads [file] into [box], then writes the box back a moment after each change; several quick changes are one write. */
    internal fun attach(box: AiMailbox, file: File, wall: () -> Long = System::currentTimeMillis): () -> Unit {
        val writer=attachWriter(box,file,wall)
        return { writer(); Unit }
    }

    internal fun attachWriter(box: AiMailbox, file: File, wall: () -> Long = System::currentTimeMillis): () -> Boolean {
        // Preserve corrupted or oversized previous state for owner recovery; never acknowledge a new watch as durable over it.
        if (file.exists() && (!file.isFile || file.length()>MAX_BYTES ||
                !runCatching { box.restore(file.readText(),wall()) }.getOrDefault(false))) return { false }
        val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "appbot-ai-mailbox").apply { isDaemon = true } }
        val waiting = AtomicBoolean(false)
        val diskLock=Any()
        val write:()->Boolean = {
            waiting.set(false)
            synchronized(diskLock) {
                runCatching {
                    val bytes=box.snapshot(wall()).toByteArray(Charsets.UTF_8)
                    if(bytes.size.toLong()>MAX_BYTES)return@runCatching false
                    val next = File(file.path + ".new")
                    java.io.FileOutputStream(next).use { out -> out.write(bytes); out.fd.sync() }
                    check(next.renameTo(file)) // old file stays whole if the new write fails
                    true
                }.getOrDefault(false)
            }
        }
        // Called with the mailbox lock: only schedule, never acquire diskLock here.
        box.onChange = { if (waiting.compareAndSet(false, true)) worker.schedule({write()}, SETTLE_MS, TimeUnit.MILLISECONDS) }
        return write
    }
}
