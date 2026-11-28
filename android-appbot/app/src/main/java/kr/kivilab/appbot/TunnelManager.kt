package kr.kivilab.appbot

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import kotlin.concurrent.thread

/**
 * Runs the bundled cloudflared binary as a quick (unnamed) Cloudflare Tunnel to the local MCP
 * server, so a remote model can reach it through a public https URL. Opt-in only: never started
 * automatically, never persisted or resumed across an app restart, and torn down the moment the
 * app process dies. Every MCP call through the tunnel still needs the bearer token -- the tunnel
 * changes only *reachability*, not *authorization*.
 *
 * Failure is always loud, never silent: a failed exec or a missing tunnel URL within the timeout
 * puts this in ERROR state with the process's own stderr tail, readable from both the UI and
 * /health's "tunnel" field. Nothing here ever logs or exposes the bearer token.
 */
object TunnelManager {

    enum class State { IDLE, STARTING, RUNNING, ERROR }

    private const val START_TIMEOUT_MS = 30_000L
    private const val TAIL_LINES = 40

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    var url: String? = null
        private set

    @Volatile
    var error: String? = null
        private set

    @Volatile
    private var process: Process? = null

    private val urlPattern: Pattern = Pattern.compile("https://[A-Za-z0-9.-]+\\.trycloudflare\\.com")

    private fun binaryPath(ctx: Context): String = ctx.applicationInfo.nativeLibraryDir + "/libcloudflared.so"

    /**
     * Android ships no /etc/resolv.conf, so cloudflared's own pure-Go DNS resolver has nothing to
     * read and falls back to a loopback nameserver nothing is listening on (observed: "lookup
     * api.trycloudflare.com on [::1]:53: ... connection refused"). GODEBUG=netdns=cgo asks Go to
     * resolve through the platform's own libc getaddrinfo (bionic on Android) instead, which does
     * know how to reach the device's real DNS. Harmless to set even if this specific binary was
     * built without cgo support, since Go then just falls back to its own resolver as before.
     */
    private fun withResolverEnv(pb: ProcessBuilder): ProcessBuilder {
        pb.environment()["GODEBUG"] = "netdns=cgo"
        return pb
    }

    /** Exec smoke test: does the bundled binary for this device's ABI actually run at all? */
    fun checkExecutable(ctx: Context): Boolean {
        return try {
            val p = withResolverEnv(ProcessBuilder(binaryPath(ctx), "--version").redirectErrorStream(true)).start()
            val finished = p.waitFor(10, TimeUnit.SECONDS)
            if (finished) p.exitValue() == 0 else { p.destroyForcibly(); false }
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun start(ctx: Context) {
        if (state == State.STARTING || state == State.RUNNING) return
        state = State.STARTING
        url = null
        error = null
        thread(name = "cloudflared-start") {
            if (!checkExecutable(ctx)) {
                error = "exec check failed: cloudflared --version did not run (binary missing, not executable, or no output within 10s)"
                state = State.ERROR
                return@thread
            }
            val tail = ArrayDeque<String>()
            try {
                val p = withResolverEnv(
                    ProcessBuilder(
                        binaryPath(ctx), "tunnel", "--url", "http://127.0.0.1:${McpServer.PORT}", "--no-autoupdate"
                    ).redirectErrorStream(true)
                ).start()
                process = p
                val reader = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
                val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
                var foundUrl: String? = null
                while (System.currentTimeMillis() < deadline) {
                    val line = reader.readLine() ?: break
                    if (tail.size >= TAIL_LINES) tail.removeFirst()
                    tail.addLast(line)
                    val m = urlPattern.matcher(line)
                    if (m.find()) {
                        foundUrl = m.group()
                        break
                    }
                    if (!p.isAlive) break
                }
                if (foundUrl != null) {
                    url = foundUrl
                    state = State.RUNNING
                    // Keep draining so the pipe never fills, and notice if cloudflared later dies.
                    thread(name = "cloudflared-drain") {
                        try {
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (tail.size >= TAIL_LINES) tail.removeFirst()
                                tail.addLast(line)
                            }
                        } catch (_: Exception) {
                        }
                        if (state == State.RUNNING) {
                            state = State.ERROR
                            error = "cloudflared exited unexpectedly:\n" + tail.joinToString("\n")
                            url = null
                        }
                        process = null
                    }
                } else {
                    try { p.destroyForcibly() } catch (_: Exception) {}
                    process = null
                    error = if (tail.isEmpty()) {
                        "no output from cloudflared within ${START_TIMEOUT_MS / 1000}s"
                    } else {
                        "no tunnel URL within ${START_TIMEOUT_MS / 1000}s; last output:\n" + tail.joinToString("\n")
                    }
                    state = State.ERROR
                }
            } catch (e: Exception) {
                process = null
                error = "could not start cloudflared: ${e.message}"
                state = State.ERROR
            }
        }
    }

    @Synchronized
    fun stop() {
        try { process?.destroyForcibly() } catch (_: Exception) {}
        process = null
        state = State.IDLE
        url = null
        error = null
    }

    /** Never includes the bearer token -- only the tunnel's own public URL and state. */
    fun statusJson(): JSONObject = JSONObject()
        .put("state", state.name)
        .put("url", url ?: JSONObject.NULL)
        .put("error", error ?: JSONObject.NULL)
}
