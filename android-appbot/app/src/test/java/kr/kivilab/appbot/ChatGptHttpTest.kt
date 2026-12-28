package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ChatGptHttpTest {
    /** One loopback answer. [answer] gets the request head and the socket. */
    private fun server(answer: (String, Socket) -> Unit, use: (String) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listening ->
            thread(isDaemon = true) {
                runCatching {
                    listening.accept().use { socket ->
                        val head = StringBuilder()
                        val input = socket.getInputStream()
                        while (!head.endsWith("\r\n\r\n")) {
                            val next = input.read()
                            if (next < 0) break
                            head.append(next.toChar())
                        }
                        answer(head.toString(), socket)
                    }
                }
            }
            use("http://127.0.0.1:${listening.localPort}/x")
        }
    }

    private fun Socket.send(text: String) = getOutputStream().run { write(text.toByteArray()); flush() }

    @Test
    fun aRefusedRequestGivesItsStatusWithoutItsBody() = server({ _, socket ->
        socket.send("HTTP/1.1 401 Unauthorized\r\nContent-Length: 6\r\nConnection: close\r\n\r\nsecret")
    }) { url ->
        val response = HttpUrlChatGptNetwork().request(ChatGptHttpRequest("GET", url, emptyMap(), ""))
        assertEquals(401, response.status)
        assertEquals("", response.body)
    }

    @Test
    fun headersAndBodyArriveAndTheStreamIsReadByLine() {
        var head = ""
        server({ request, socket ->
            head = request
            val body = "data: one\ndata: two\n"
            socket.send("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body")
        }) { url ->
            val reader = HttpUrlChatGptNetwork().openLines(
                ChatGptHttpRequest("POST", url, mapOf("Authorization" to "Bearer t"), "hello")
            )
            assertEquals(200, reader.status)
            assertEquals(listOf("data: one", "data: two"), listOf(reader.readLine(), reader.readLine()))
            assertNull(reader.readLine())
            reader.close()
        }
        assertTrue(head.startsWith("POST /x"))
        assertTrue(head.contains("Authorization: Bearer t"))
        assertTrue(head.contains("Content-Length: 5"))
    }

    /** The server sends one line and then nothing: cancelling must not wait for the next line or the read timeout. */
    @Test
    fun cancellingASilentStreamEndsWithinASecond() {
        val release = CountDownLatch(1)
        server({ _, socket ->
            val line = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"hi\"}\n"
            socket.send("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n$line")
            release.await(30, TimeUnit.SECONDS)
        }) { url ->
            val reader = HttpUrlChatGptNetwork().openLines(ChatGptHttpRequest("GET", url, emptyMap(), ""))
            val cancelAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
            val result = ChatGptResponses.read(reader) { System.nanoTime() >= cancelAt }
            val lateMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelAt)
            release.countDown()
            assertFalse(result.completed)
            assertEquals("hi", result.text)
            assertTrue("ended $lateMillis ms after the cancel", lateMillis < 1000)
        }
    }
}
