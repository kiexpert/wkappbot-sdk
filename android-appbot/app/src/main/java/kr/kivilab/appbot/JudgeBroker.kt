package kr.kivilab.appbot

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.Semaphore

/**
 * A socket that judges a command and never runs it, for the family hook's commands too long for its shell gate
 * (wkjudge.c). It is apart from [ProcBroker] on purpose: that one runs programs, and agy is given only this name.
 * One line in, `judge "<command>"`; `allow` or `refused` back.
 */
internal object JudgeBroker {
    private const val MAX_REQUEST = 64 * 1024 + 16
    private val running = Semaphore(4)
    private var name: String? = null

    /** What the family hook needs, in agy's environment. */
    fun environment(ctx: Context): Map<String, String> = mapOf(
        "WK_JUDGE" to File(ctx.applicationInfo.nativeLibraryDir, "libwkjudge.so").path,
        "WK_JUDGE_SOCKET" to name(ctx))

    @Synchronized
    private fun name(ctx: Context): String = name ?: run {
        val app = ctx.applicationContext
        val fresh = "wkjudge-" + UUID.randomUUID().toString()
        val server = LocalServerSocket(fresh)
        Thread({
            while (true) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                Thread({ serve(app, client) }, "appbot-judge").apply { isDaemon = true }.start()
            }
        }, "appbot-judge-accept").apply { isDaemon = true }.start()
        fresh.also { name = it }
    }

    private fun serve(ctx: Context, client: LocalSocket) {
        client.use {
            if (runCatching { client.peerCredentials.uid }.getOrNull() != android.os.Process.myUid()) return
            if (!running.tryAcquire()) return
            try {
                client.soTimeout = 5_000
                val command = command(client) ?: return
                val answer = if (CoreCommandGate.validate(ctx, command) == null) "allow\n" else "refused\n"
                client.outputStream.write(answer.toByteArray(Charsets.UTF_8))
                client.outputStream.flush()
            } catch (e: Exception) {
                Log.w("AppBotShell", "a command could not be judged", e) // no answer is a refusal
            } finally {
                running.release()
            }
        }
    }

    /** The one command of `judge "<json string>"`, or null for anything else, trailing text included. */
    private fun command(client: LocalSocket): String? {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = client.inputStream.read()
            if (b < 0) return null
            if (b == '\n'.code) break
            if (line.size() >= MAX_REQUEST) return null
            line.write(b)
        }
        return parse(line.toString("UTF-8"))
    }

    internal fun parse(line: String): String? {
        if (!line.startsWith("judge \"")) return null
        return runCatching { // an unterminated string throws: that is no command either
            val rest = JSONTokener(line.removePrefix("judge "))
            val command = rest.nextValue() as? String
            command.takeIf { rest.nextClean() == 0.toChar() }
        }.getOrNull()
    }
}
