package kr.kivilab.appbot

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID

/**
 * One browser sign-in for the owner's ChatGPT plan. The owner opens [url] in the phone's own browser and signs in there; the browser comes
 * back to a port on this phone. The page, the logs and the messages never carry the code or a token.
 */
internal class ChatGptSignIn(
    private val network: ChatGptNetwork,
    private val store: ChatGptTokenStore,
    private val hostIdFile: File,
    private val waitMs: Long = WAIT_MS,
    private val background: (() -> Unit) -> Unit = { Thread(it, "chatgpt-sign-in").apply { isDaemon = true }.start() }
) {
    private class Waiting(val url: String, val server: ServerSocket)

    private var waiting: Waiting? = null

    /**
     * The address to open: the sign-in that already waits (the owner may be typing in it), or a new one. [newLogin] closes the waiting
     * one first, so its address stops working and the new one has a fresh state, nonce and PKCE verifier.
     */
    @Synchronized
    fun url(newLogin: Boolean = false): String {
        if (newLogin) cancel()
        waiting?.let { if (!it.server.isClosed) return it.url }
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val saved = store.load()?.clientId
        val state = ChatGptPlanAuth.randomValue()
        val nonce = ChatGptPlanAuth.randomValue()
        val pkce = ChatGptPlanAuth.pkce()
        val url = ChatGptPlanAuth.authorizeUrl(
            server.localPort, state, nonce, pkce,
            clientId = saved ?: ChatGptPlanAuth.DYNAMIC_CLIENT_ID,
            extAgentHostId = hostId()
        )
        waiting = Waiting(url, server)
        background {
            server.use { listen(it, state, nonce, pkce, saved) }
        }
        return url
    }

    @Synchronized
    fun cancel() {
        waiting?.server?.close()
        waiting = null
    }

    private fun listen(server: ServerSocket, state: String, nonce: String, pkce: ChatGptPkce, saved: String?) {
        val end = System.nanoTime() + waitMs * 1_000_000
        while (true) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) return
            try {
                server.soTimeout = left.toInt().coerceAtLeast(1)
                server.accept().use { if (answer(it, server.localPort, state, nonce, pkce, saved)) return }
            } catch (_: SocketTimeoutException) {
                // a silent client or the end of the wait; the loop checks which
            } catch (_: IOException) {
                if (server.isClosed) return
            }
        }
    }

    /** True once the token is saved. A stray path, a wrong state or a refused sign-in leaves the wait open for the real answer. */
    private fun answer(client: Socket, port: Int, state: String, nonce: String, pkce: ChatGptPkce, saved: String?): Boolean {
        client.soTimeout = CLIENT_MS
        val request = line(client.getInputStream())
        while (line(client.getInputStream()).isNotEmpty()) Unit
        val words = request.split(' ')
        val target = words.getOrElse(1) { "" }
        if (words[0] != "GET" || target.substringBefore('?') != "/auth/callback") {
            page(client, "404 Not Found", "Not found")
            return false
        }
        val done = try {
            val callback = ChatGptPlanAuth.parseCallback(target, state, saved == null, saved).getOrThrow()
            // the code exchange runs outside any lock; only the save takes the one renewal lock, so a renewal that was
            // already in flight cannot overwrite this newer sign-in with an older account.
            val token = ChatGptPlanAuth.exchange(network, callback, pkce,
                "http://127.0.0.1:$port/auth/callback", ChatGptPlanAuth.fetchJwks(network), nonce)
            ChatGptPlanAuth.saveSignIn(store, token)
            true
        } catch (_: Exception) {
            false // the reason may quote the callback, so it is not shown or logged
        }
        try {
            page(client, if (done) "200 OK" else "400 Bad Request",
                if (done) "Sign-in finished. Return to AppBot." else "Sign-in failed. Close this page and ask AppBot for a new sign-in.")
        } catch (e: IOException) {
            if (!done) throw e // the browser left early; a saved sign-in still counts
        }
        return done
    }

    private fun page(client: Socket, status: String, text: String) {
        val body = "<!doctype html><meta name=viewport content=\"width=device-width\"><title>AppBot</title><p>$text</p>".toByteArray()
        client.getOutputStream().apply {
            write(("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\n" +
                "Referrer-Policy: no-referrer\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
            write(body)
            flush()
        }
    }

    private fun line(input: InputStream): String {
        val out = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) return out.toString().trimEnd('\r')
            if (out.length >= MAX_LINE) throw IOException("request line too long")
            out.append(b.toChar())
        }
    }

    /** One random id for this installation, as the sign-in service asks for. */
    private fun hostId(): String {
        val kept = if (hostIdFile.isFile) hostIdFile.readText().trim() else ""
        if (HOST_ID.matches(kept)) return kept
        val fresh = "urn:uuid:${UUID.randomUUID()}"
        hostIdFile.parentFile?.mkdirs()
        hostIdFile.writeText(fresh)
        return fresh
    }

    companion object {
        const val WAIT_MS = 5 * 60_000L
        private const val CLIENT_MS = 5_000
        private const val MAX_LINE = 16_384
        private val HOST_ID = Regex("urn:uuid:[0-9a-f-]{36}")
    }
}
