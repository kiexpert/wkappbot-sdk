package kr.kivilab.appbot

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import java.net.HttpURLConnection
import java.io.File
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The socket one token-carrying gh run talks to ([ExecGhGateway]), a file in that run's private folder, gone when the run
 * ends. The token stays in this process. Only the gh child itself is answered, told by the uid and pid the socket reports
 * for its peer: another program of the same user gets nothing.
 */
internal class ExecGhSocket(private val token: String, folder: File,
                            /** The command line was classified as only reading ([ExecGhAuth.writes]). */
                            private val readOnly: Boolean) : AutoCloseable {
    val path: String = File(folder, "gh.sock").path
    private val bound = LocalSocket().apply { bind(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM)) }
    private val server = LocalServerSocket(bound.fileDescriptor)
    private val known = CountDownLatch(1)
    @Volatile private var child = -1
    @Volatile private var closed = false

    init {
        thread("appbot-gh-accept") {
            var backoff = 10L
            while (!closed) {
                // One failed accept must not end the run's socket: keep taking connections until close(), backing
                // off (10 ms up to 1 s) so a lasting error such as exhausted file descriptors does not spin.
                val client = try {
                    server.accept()
                } catch (e: Exception) {
                    if (closed) break
                    Log.w("AppBotShell", "gh accept failed: ${e.javaClass.simpleName}")
                    Thread.sleep(backoff)
                    backoff = minOf(backoff * 2, 1_000L)
                    continue
                }
                backoff = 10L
                if (closed) client.close() else thread("appbot-gh") { serve(client) }
            }
            runCatching { server.close() }
            runCatching { bound.close() }
        }
    }

    /** The gh child's pid; without one nobody is answered. */
    fun expect(pid: Int?) {
        child = pid ?: -1
        known.countDown()
    }

    private fun serve(client: LocalSocket) {
        client.use {
            try {
                // Bounds only the read of gh's own request line/headers on this local socket (never the GitHub call,
                // which uses the HTTP read timeout); a connection that sends nothing cannot hold its thread.
                runCatching { client.setSoTimeout(15_000) }
                if (!known.await(10, TimeUnit.SECONDS)) return
                val peer = client.peerCredentials
                if (peer.uid != android.os.Process.myUid() || peer.pid != child) return
                ExecGhGateway.exchange(client.inputStream, client.outputStream, token, readOnly, ::send)
            } catch (e: Exception) {
                Log.w("AppBotShell", "a gh request was not answered: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun send(request: ExecGhGateway.Request): ExecGhGateway.Response = try {
        forward(request)
    } catch (e: java.io.IOException) {
        Log.w("AppBotShell", "gh: could not reach ${request.host}: ${ExecGhGateway.why(e)}")
        throw e
    }

    private fun forward(request: ExecGhGateway.Request): ExecGhGateway.Response {
        val connection = URL("https://${request.host}${request.path}").openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false // gh follows them itself, back through this socket
        // ExecTool.TIMEOUT_SEC is 30 s for the whole gh run: answer (502, with the reason) before that hard stop.
        connection.connectTimeout = 8_000
        connection.readTimeout = 22_000
        connection.requestMethod = request.method
        for ((name, value) in request.headers) connection.addRequestProperty(name, value)
        // These methods go with a body, an empty one too.
        if (request.body != null || request.method in setOf("POST", "PUT", "PATCH")) {
            connection.doOutput = true
            if (request.length >= 0) connection.setFixedLengthStreamingMode(request.length) else connection.setChunkedStreamingMode(0)
            connection.outputStream.use { out -> request.body?.copyTo(out) }
        }
        val status = connection.responseCode
        val headers = connection.headerFields.entries.filter { it.key != null }.flatMap { (k, values) -> values.map { k to it } }
        return ExecGhGateway.Response(status, connection.responseMessage.orEmpty(), headers,
            if (status >= 400) connection.errorStream else connection.inputStream)
    }

    override fun close() {
        closed = true
        known.countDown()
        // accept() does not return when the server socket is closed under it, so one connection wakes it.
        runCatching { LocalSocket().use { it.connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM)) } }
        File(path).delete()
    }

    private fun thread(name: String, body: () -> Unit) = Thread({ body() }, name).apply { isDaemon = true }.start()
}
