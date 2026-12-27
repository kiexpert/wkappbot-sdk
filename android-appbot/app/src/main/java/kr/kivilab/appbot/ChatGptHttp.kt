package kr.kivilab.appbot

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

internal class HttpUrlChatGptNetwork : ChatGptSectorNetwork {
    override fun request(request: ChatGptHttpRequest): ChatGptHttpResponse {
        val connection = open(request)
        return try {
            val status = connection.responseCode
            val headers = connection.headerFields.entries
                .filter { it.key != null }
                .associate { it.key!! to it.value.orEmpty().joinToString(",") }
            val body = if (status in 200..299) {
                connection.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            } else {
                ""
            }
            ChatGptHttpResponse(status, headers, body)
        } finally {
            connection.disconnect()
        }
    }

    override fun openLines(request: ChatGptHttpRequest): ChatGptStatusLineReader {
        val connection = open(request)
        return try {
            val status = connection.responseCode
            if (status != 200) {
                connection.disconnect()
                EmptyStatusLineReader(status)
            } else {
                ConnectionStatusLineReader(status, connection, connection.inputStream)
            }
        } catch (error: Throwable) {
            connection.disconnect()
            throw error
        }
    }

    private fun open(request: ChatGptHttpRequest): HttpURLConnection {
        val connection = URL(request.url).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.requestMethod = request.method
        connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
        connection.readTimeout = READ_TIMEOUT_MILLIS
        request.headers.forEach { (name, value) ->
            connection.setRequestProperty(name, value)
        }
        if (request.body.isNotEmpty() && request.method != "GET") {
            connection.doOutput = true
            connection.outputStream.use {
                it.write(request.body.toByteArray(StandardCharsets.UTF_8))
            }
        }
        return connection
    }

    private class EmptyStatusLineReader(
        override val status: Int
    ) : ChatGptStatusLineReader {
        override fun readLine(): String? = null
        override fun close() {}
    }

    private class ConnectionStatusLineReader(
        override val status: Int,
        private val connection: HttpURLConnection,
        input: InputStream
    ) : ChatGptStatusLineReader {
        private val reader = BufferedReader(
            InputStreamReader(input, StandardCharsets.UTF_8)
        )

        override fun readLine(): String? = reader.readLine()

        override fun close() {
            // The connection first: a reader that is waiting for a line holds the lock that closing it needs.
            connection.disconnect()
            try {
                reader.close()
            } catch (_: IOException) {
                // Already gone with the connection.
            }
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MILLIS = 15_000
        const val READ_TIMEOUT_MILLIS = 120_000
    }
}
