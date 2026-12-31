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
        runCatching { durableWriter=attachWriter(AiNotificationTools.mailbox, File((ctx.applicationContext ?: ctx).noBackupFilesDir, NAME), onRecovery={ android.util.Log.w("AiMailboxFile", it) }) }
    }

    /** Watch ingress waits for this private file commit before acknowledging the gateway. */
    fun flushNow():Boolean=durableWriter?.invoke()==true

    /** Loads [file] into [box], then writes the box back a moment after each change; several quick changes are one write. */
    internal fun attach(box: AiMailbox, file: File, wall: () -> Long = System::currentTimeMillis): () -> Unit {
        val writer=attachWriter(box,file,wall=wall)
        return { writer(); Unit }
    }

    internal fun attachWriter(box: AiMailbox, file: File,
                              moveCorrupt: (File, File) -> Boolean = File::renameTo,
                              onRecovery: (String) -> Unit = {},
                              wall: () -> Long = System::currentTimeMillis): () -> Boolean {
        // Preserve damaged state first; after quarantine the ordinary mailbox can continue saving.
        var recoveryPending = file.exists() && (!file.isFile || file.length()>MAX_BYTES ||
            !runCatching { box.restore(file.readText(),wall()) }.getOrDefault(false))
        val needsRecovery = recoveryPending
        val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "appbot-ai-mailbox").apply { isDaemon = true } }
        val waiting = AtomicBoolean(false)
        val diskLock=Any()
        val write:()->Boolean = {
            waiting.set(false)
            synchronized(diskLock) {
                runCatching {
                    if (recoveryPending) {
                        val backup=File(file.parentFile,file.name+".corrupt-"+java.util.UUID.randomUUID())
                        if(file.exists() && (backup.exists() || !moveCorrupt(file,backup))) {
                            runCatching { onRecovery("corrupt_recovery_pending") }
                            return@runCatching false
                        }
                        recoveryPending=false
                        runCatching { onRecovery("corrupt_preserved") }
                    }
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
        if(needsRecovery)write()
        return write
    }
}
