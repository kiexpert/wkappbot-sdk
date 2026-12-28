package kr.kivilab.appbot

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Semaphore

/**
 * The phone's `wkappbot` command for a shell the app starts (agy, exec): the read-only skill catalogue, nothing else.
 * The `wkappbot` link in PATH is libwkcli.so (runtimes/wkcli.c); it sends its arguments over an abstract socket and prints
 * the answer. Only `skill ...` and `reflex ...` reach [SkillCatalogue]; every other verb is refused with a fixed text, so
 * this road starts no program, reads no file and reaches no other tool (unlike [ProcBroker] and [JudgeBroker], it neither
 * runs nor judges anything). The family hook still judges the `wkappbot ...` command line that agy runs.
 * Wire: each argument, then a NUL, then one more NUL; back: '0' (ok) or '1' (failed), then the UTF-8 text.
 */
internal object CliBroker {
    private const val MAX_REQUEST = 64 * 1024
    private const val MAX_ARGS = 64
    private val SKILL_READS = setOf("read", "show", "search", "find", "list", "ls")
    private val running = Semaphore(4)
    private var name: String? = null

    const val USAGE = "usage: wkappbot <command>\n" +
        "On this phone's shell: wkappbot skill read <id> [--keep FRAGMENT] | skill search <words> | skill list [app] | reflex <words>"
    const val NOT_HERE = "wkappbot on this phone's shell answers only the read-only skill catalogue " +
        "(skill read|search|list, reflex <words>). Nothing was run. Use the app's wkappbot_cli tool for anything else."

    /** What the `wkappbot` link needs, in the environment of a shell the app starts. */
    fun environment(ctx: Context): Map<String, String> = mapOf("WKAPPBOT_CLI_SOCKET" to name(ctx))

    @Synchronized
    private fun name(ctx: Context): String = name ?: run {
        val app = ctx.applicationContext
        val fresh = "wkcli-" + UUID.randomUUID().toString()
        val server = LocalServerSocket(fresh)
        Thread({
            while (true) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                Thread({ serve(app, client) }, "appbot-cli").apply { isDaemon = true }.start()
            }
        }, "appbot-cli-accept").apply { isDaemon = true }.start()
        fresh.also { name = it }
    }

    private fun serve(ctx: Context, client: LocalSocket) {
        client.use {
            // the name is random, but a name is not a lock: only this app's own processes are answered
            if (runCatching { client.peerCredentials.uid }.getOrNull() != android.os.Process.myUid()) return
            if (!running.tryAcquire()) return
            try {
                client.soTimeout = 10_000
                val argv = readArgs(client.inputStream) ?: return
                val (text, failed) = answer(argv)
                writeReply(client.outputStream, text, failed)
            } catch (e: Exception) {
                Log.w("AppBotShell", "the wkappbot command was not answered", e) // no reply: the client says so
            } finally {
                running.release()
            }
        }
    }

    /**
     * The answer for one command line. [catalogue] is [SkillCatalogue.answer] (null: not a catalogue verb); a test stands
     * in for the network. Only the reading verbs are passed to it: `skill read|show|search|find|list|ls` and `reflex ...`. A verb that
     * writes (edit, contribute, add, delete, like) or one not known here is refused on the phone, whatever the catalogue would answer.
     */
    internal fun answer(argv: List<String>, catalogue: (List<String>) -> Pair<String, Boolean>? = { SkillCatalogue.answer(it) }): Pair<String, Boolean> {
        val head = argv.firstOrNull()?.lowercase() ?: return USAGE to true
        if (head == "help" || head == "--help" || head == "-h") return USAGE to false
        if (!McpActionGate.gatewayVerb(argv)) return NOT_HERE to true
        if (head == "skill" && argv.getOrNull(1)?.lowercase() !in SKILL_READS) return NOT_HERE to true
        return catalogue(argv) ?: (USAGE to true)
    }

    /** The NUL-ended arguments of one request, closed by an empty argument; null when cut, over [limit] bytes or too many. */
    internal fun readArgs(input: InputStream, limit: Int = MAX_REQUEST): List<String>? {
        val args = ArrayList<String>()
        val word = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val b = input.read()
            if (b < 0 || ++total > limit) return null
            if (b == 0) {
                if (word.size() == 0) return args // the empty argument closes the request
                if (args.size >= MAX_ARGS) return null
                args.add(word.toString("UTF-8"))
                word.reset()
            } else word.write(b)
        }
    }

    /** '0' (ok) or '1' (failed), then the answer text. */
    internal fun writeReply(out: OutputStream, text: String, failed: Boolean) {
        out.write(if (failed) '1'.code else '0'.code)
        out.write(text.toByteArray(Charsets.UTF_8))
        out.flush()
    }
}
