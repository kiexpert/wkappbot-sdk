package kr.kivilab.appbot

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetAddress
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

    /**
     * cloudflared's own last output lines, live -- not just on failure. Lets /health and CI show
     * what cloudflared is actually doing after it prints the tunnel URL but before (or instead of)
     * a real connection coming up, since reaching RUNNING only means the URL line matched, not
     * that the edge connection it depends on is actually live yet. Never contains the bearer
     * token: this is cloudflared's own process output, a separate process that never sees it.
     */
    @Volatile
    var lastOutput: String = ""
        private set

    @Volatile
    private var process: Process? = null

    private const val PREFS_KEY_START_COUNT = "tunnel_start_count"

    /**
     * How many times [start] has actually attempted to open a new tunnel process this install --
     * persisted (not just in-memory) so CI can read it from a single /health call after the whole
     * run, proving the Cloudflare free-tier spec's "at most one quick tunnel per job, reused
     * across checks" without needing to watch cloudflared's own process list live. Never
     * incremented by a no-op call (state already STARTING/RUNNING -- see [start]'s own guard).
     */
    fun startCount(ctx: Context): Int =
        ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).getInt(PREFS_KEY_START_COUNT, 0)

    private fun recordStartAttempt(ctx: Context) {
        val p = ctx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)
        p.edit().putInt(PREFS_KEY_START_COUNT, p.getInt(PREFS_KEY_START_COUNT, 0) + 1).apply()
    }

    private val urlPattern: Pattern = Pattern.compile("https://[A-Za-z0-9.-]+\\.trycloudflare\\.com")
    private val registeredPattern: Pattern = Pattern.compile("[Rr]egistered tunnel connection")

    // cloudflared's own edge-discovery DNS lookup (_v2-origintunneld._tcp.argotunnel.com) fails the
    // same way as the quick-tunnel registration call did (no /etc/resolv.conf on Android) -- and
    // unlike that one, there is no built-in fallback that actually rescues it in practice (observed:
    // cloudflared retries a few times, then shuts down). Resolve the two global edge regions
    // ourselves via Android's own (working) resolver and hand cloudflared the IPs directly via
    // --edge, which StaticEdge then uses with no further DNS lookup needed. Hostnames and port
    // confirmed from Cloudflare's own firewall docs (developers.cloudflare.com/cloudflare-one/
    // networks/connectors/cloudflare-tunnel/configure-tunnels/tunnel-with-firewall/); the hardcoded
    // IPs there are a fallback only, used solely if resolving those hostnames also fails.
    private const val EDGE_PORT = 7844
    private val EDGE_HOSTS = listOf("region1.v2.argotunnel.com", "region2.v2.argotunnel.com")
    private val EDGE_IP_FALLBACK = listOf(
        "198.41.192.167", "198.41.192.67", "198.41.192.57",
        "198.41.200.13", "198.41.200.193", "198.41.200.33"
    )

    private fun resolveEdgeIps(): List<String> {
        val ips = mutableListOf<String>()
        for (host in EDGE_HOSTS) {
            try {
                InetAddress.getAllByName(host).filterIsInstance<Inet4Address>().take(3).forEach {
                    it.hostAddress?.let { addr -> ips.add(addr) }
                }
            } catch (_: Exception) {
                // this region's hostname didn't resolve either -- the other one, or the fallback, covers it
            }
        }
        return ips.ifEmpty { EDGE_IP_FALLBACK }
    }

    private fun binaryPath(ctx: Context): String = ctx.applicationInfo.nativeLibraryDir + "/libcloudflared.so"

    /** Exec smoke test: does the bundled binary for this device's ABI actually run at all? */
    fun checkExecutable(ctx: Context): Boolean {
        return try {
            val p = ProcessBuilder(binaryPath(ctx), "--version").redirectErrorStream(true).start()
            val finished = p.waitFor(10, TimeUnit.SECONDS)
            if (finished) p.exitValue() == 0 else { p.destroyForcibly(); false }
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun start(ctx: Context) {
        if (state == State.STARTING || state == State.RUNNING) return
        recordStartAttempt(ctx)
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
                // cloudflared's own pure-Go DNS resolver can't look up api.trycloudflare.com on
                // Android (no /etc/resolv.conf to read; confirmed GODEBUG=netdns=cgo is a no-op,
                // meaning this binary has no cgo resolver compiled in either). QuickServiceRelay
                // stands in for that one registration call, using Android's own DNS-aware HTTP
                // stack. See QuickServiceRelay's own doc comment for the source confirming
                // --quick-service is real and matches the endpoint it forwards to.
                QuickServiceRelay.start()
                val edgeArgs = resolveEdgeIps().flatMap { listOf("--edge", "$it:$EDGE_PORT") }
                val p = ProcessBuilder(
                    listOf(
                        binaryPath(ctx), "tunnel", "--url", "http://127.0.0.1:${McpServer.PORT}",
                        "--no-autoupdate", "--no-prechecks", "--edge-ip-version", "4",
                        "--quick-service", "http://127.0.0.1:${QuickServiceRelay.PORT}"
                    ) + edgeArgs
                ).redirectErrorStream(true).start()
                process = p
                val reader = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
                val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
                var foundUrl: String? = null
                var registered = false
                while (System.currentTimeMillis() < deadline) {
                    val line = reader.readLine() ?: break
                    if (tail.size >= TAIL_LINES) tail.removeFirst()
                    tail.addLast(line)
                    lastOutput = tail.joinToString("\n")
                    if (foundUrl == null) {
                        val m = urlPattern.matcher(line)
                        if (m.find()) foundUrl = m.group()
                    }
                    if (registeredPattern.matcher(line).find()) registered = true
                    // Both signals matter: the URL alone doesn't mean the edge connection is up --
                    // a silent retry (or a process that later gives up) must never read as RUNNING.
                    if (foundUrl != null && registered) break
                    if (!p.isAlive) break
                }
                if (foundUrl != null && registered) {
                    url = foundUrl
                    state = State.RUNNING
                    // Keep draining so the pipe never fills, and notice if cloudflared later dies.
                    thread(name = "cloudflared-drain") {
                        try {
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (tail.size >= TAIL_LINES) tail.removeFirst()
                                tail.addLast(line)
                                lastOutput = tail.joinToString("\n")
                            }
                        } catch (_: Exception) {
                        }
                        if (state == State.RUNNING) {
                            state = State.ERROR
                            error = "cloudflared exited unexpectedly:\n" + tail.joinToString("\n")
                            url = null
                        }
                        process = null
                        QuickServiceRelay.stop()
                    }
                } else {
                    try { p.destroyForcibly() } catch (_: Exception) {}
                    process = null
                    QuickServiceRelay.stop()
                    error = when {
                        tail.isEmpty() -> "no output from cloudflared within ${START_TIMEOUT_MS / 1000}s"
                        foundUrl == null -> "no tunnel URL within ${START_TIMEOUT_MS / 1000}s; last output:\n" + tail.joinToString("\n")
                        else -> "tunnel URL appeared but no edge connection was ever registered within ${START_TIMEOUT_MS / 1000}s; last output:\n" + tail.joinToString("\n")
                    }
                    state = State.ERROR
                }
            } catch (e: Exception) {
                process = null
                QuickServiceRelay.stop()
                error = "could not start cloudflared: ${e.message}"
                state = State.ERROR
            }
        }
    }

    @Synchronized
    fun stop() {
        try { process?.destroyForcibly() } catch (_: Exception) {}
        process = null
        QuickServiceRelay.stop()
        state = State.IDLE
        url = null
        error = null
        lastOutput = ""
    }

    /** Never includes the bearer token -- only the tunnel's own public URL, state and output. */
    fun statusJson(ctx: Context): JSONObject = JSONObject()
        .put("state", state.name)
        .put("url", url ?: JSONObject.NULL)
        .put("error", error ?: JSONObject.NULL)
        .put("lastOutput", lastOutput)
        .put("startCount", startCount(ctx))
}
