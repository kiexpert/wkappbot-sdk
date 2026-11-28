package kr.kivilab.appbot

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import kotlin.concurrent.thread

/**
 * Relays cloudflared's quick-tunnel registration call (POST <quick-service>/tunnel) to the real
 * https://api.trycloudflare.com/tunnel using Android's own HTTP stack. Needed because the bundled
 * cloudflared binary's pure-Go DNS resolver has no /etc/resolv.conf to read on Android and fails
 * outright trying to look up api.trycloudflare.com itself (see TunnelManager); Android's own
 * HttpURLConnection resolves through the system DNS resolver and is unaffected. cloudflared is
 * pointed at this relay via the hidden --quick-service flag, confirmed in its own source
 * (cmd/cloudflared/tunnel/cmd.go) to default to exactly the real endpoint this relay forwards to.
 * Loopback-only, started and stopped with each tunnel attempt.
 */
object QuickServiceRelay {

    const val PORT = 18765
    private const val REAL_ENDPOINT = "https://api.trycloudflare.com/tunnel"

    @Volatile
    private var server: ServerSocket? = null

    @Synchronized
    fun start() {
        if (server != null) return
        val s = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))
        server = s
        thread(name = "quick-service-relay") {
            try {
                while (true) {
                    val client = s.accept()
                    thread(name = "quick-service-relay-client") { handle(client) }
                }
            } catch (_: Exception) {
                // accept() throws once stop() closes the socket -- expected shutdown, not an error.
            }
        }
    }

    @Synchronized
    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        server = null
    }

    private fun handle(sock: Socket) {
        sock.use { c ->
            if (!c.inetAddress.isLoopbackAddress) return
            val reader = BufferedReader(InputStreamReader(c.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val body = CharArray(length)
            var read = 0
            while (read < length) {
                val n = reader.read(body, read, length - read)
                if (n < 0) break
                read += n
            }
            val out = c.getOutputStream()
            if (!requestLine.startsWith("POST /tunnel ")) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
                out.flush()
                return
            }
            try {
                val conn = URL(REAL_ENDPOINT).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                conn.setRequestProperty("Content-Type", headers["content-type"] ?: "application/json")
                conn.setRequestProperty("User-Agent", headers["user-agent"] ?: "cloudflared-appbot-relay")
                conn.outputStream.use { it.write(String(body, 0, read).toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val respBody = (if (code in 200..299) conn.inputStream else conn.errorStream)?.readBytes() ?: ByteArray(0)
                val contentType = conn.getHeaderField("Content-Type") ?: "application/json"
                val head = "HTTP/1.1 $code ${conn.responseMessage ?: ""}\r\nContent-Type: $contentType\r\n" +
                    "Content-Length: ${respBody.size}\r\nConnection: close\r\n\r\n"
                out.write(head.toByteArray(Charsets.UTF_8))
                out.write(respBody)
                out.flush()
            } catch (e: Exception) {
                val msg = "quick-service relay could not reach $REAL_ENDPOINT: ${e.message}"
                val bytes = msg.toByteArray(Charsets.UTF_8)
                out.write(
                    ("HTTP/1.1 502 Bad Gateway\r\nContent-Type: text/plain\r\n" +
                        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
                )
                out.write(bytes)
                out.flush()
            }
        }
    }
}
