package kr.kivilab.appbot

import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * One request of the bundled gh over its `http_unix_socket`, where it speaks plain HTTP/1.1. The sign-in is added here,
 * outside the gh process, only for the two hosts of GitHub's API, compared exactly; a request for another host (where a
 * download or a log redirects to) goes on unsigned. What gh wrote in Authorization is a placeholder and is dropped. The
 * real method and path of a signed request are judged here too, whatever words the command line used.
 */
internal object ExecGhGateway {
    class Request(val method: String, val host: String, val path: String, val headers: List<Pair<String, String>>,
                  /** -1: not known (the request came in chunks). */ val length: Long, val body: InputStream?)

    class Response(val status: Int, val reason: String, val headers: List<Pair<String, String>>, val body: InputStream?)

    private val SIGNED_HOSTS = setOf("api.github.com", "uploads.github.com")
    private val METHODS = setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE")
    private val HOST = Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+")
    private val NOT_FORWARDED = setOf("host", "authorization", "proxy-authorization", "connection", "content-length", "transfer-encoding", "expect")
    private val NOT_RETURNED = setOf("connection", "content-length", "transfer-encoding", "keep-alive")
    private const val MAX_HEAD = 64 * 1024

    /** Reads one request from [input], sends it with [send] and writes the answer to [output]; the connection then closes. */
    fun exchange(input: InputStream, output: OutputStream, token: String, readOnly: Boolean, send: (Request) -> Response) {
        val request = runCatching { read(input, token) }.getOrNull() ?: return write(output, Response(400, "Bad Request", emptyList(), null), false)
        val (sent, refused) = runCatching { judged(request, readOnly) }.getOrElse { request to "the request could not be read" }
        if (refused != null) return write(output, Response(403, "Forbidden", listOf("Content-Type" to "application/json"),
            "{\"message\":\"AppBot did not send this: $refused\"}".byteInputStream()), false)
        val response = try { send(sent) } catch (e: IOException) {
            Response(502, "Bad Gateway", listOf("Content-Type" to "application/json"), org.json.JSONObject()
                .put("message", "AppBot could not reach ${request.host} (${why(e)})").toString().byteInputStream())
        }
        write(output, response, request.method == "HEAD")
    }

    private const val MAX_JUDGED = 1 shl 20
    private val MUTATION = Regex("\\bmutation\\b")
    private val SLASHES = Regex("/+")
    private val GIT_REF = Regex("/repos/[^/]+/[^/]+/git/refs/.+")
    private val DESTRUCTIVE_MUTATION = Regex("\\bdelete[A-Z][A-Za-z0-9]*|\\bupdateRefs?\\b")

    /** Why this request may not go out with the sign-in (with the request to send, its body read back when it was judged). */
    private fun judged(r: Request, readOnly: Boolean): Pair<Request, String?> {
        if (r.host !in SIGNED_HOSTS) return r to null // it carries no sign-in
        if (r.method == "DELETE") return r to "a delete call does not run with the saved sign-in"
        val path = java.net.URLDecoder.decode(r.path.substringBefore('?'), "UTF-8").replace(SLASHES, "/").trimEnd('/')
        // The server may resolve a dot segment into a path the patterns below did not match.
        if (path.split('/').any { it == "." || it == ".." }) return r to "a path with dot segments does not run with the saved sign-in"
        val graphql = path == "/graphql"
        // A command classified as only reading sends nothing that writes, whatever it turns out to do.
        val reading = "a command that only reads sends nothing that writes"
        if (readOnly && r.method != "GET" && r.method != "HEAD" && !(graphql && r.method == "POST")) return r to reading
        if (!graphql && !(r.method == "PATCH" && GIT_REF.matches(path))) return r to null
        // Only the body is judged here, so nothing may be said in the address.
        if ('?' in r.path) return r to "a judged call takes no query string with the saved sign-in"
        val body = r.body ?: return r to reading.takeIf { readOnly && r.method == "POST" }
        val bytes = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val n = body.read(chunk)
            if (n < 0) break
            if (bytes.size() + n > MAX_JUDGED) return r to "a request too long to be judged does not run with the saved sign-in"
            bytes.write(chunk, 0, n)
        }
        val json = org.json.JSONObject(bytes.toString("UTF-8"))
        val refused = when {
            graphql && readOnly && MUTATION.containsMatchIn(json.optString("query")) -> reading
            graphql -> "a destructive GraphQL mutation does not run with the saved sign-in".takeIf {
                DESTRUCTIVE_MUTATION.containsMatchIn(json.optString("query")) }
            else -> "a forced ref update does not run with the saved sign-in".takeIf { json.optString("force") == "true" }
        }
        // What goes out is what was judged: the body written again from the parsed object, so no second reading of it differs.
        val judgedBytes = json.toString().toByteArray(Charsets.UTF_8)
        return Request(r.method, r.host, r.path, r.headers, judgedBytes.size.toLong(), judgedBytes.inputStream()) to refused
    }

    private val URLS = Regex("[a-z]+://\\S+")

    /** What a failed connection said (class, then host and errno); an address in it is cut, as it may carry a signed query. */
    fun why(e: IOException): String {
        val said = generateSequence<Throwable>(e) { it.cause }.take(3).mapNotNull { it.message }.distinct().joinToString("; ")
        return (e.javaClass.simpleName + ": " + said.replace(URLS, "(address)")).take(300)
    }

    private fun read(input: InputStream, token: String): Request {
        var total = 0
        fun line(): String {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0 || ++total > MAX_HEAD) throw IOException("cut or too long")
                if (b == '\n'.code) return out.toString("ISO-8859-1").removeSuffix("\r")
                out.write(b)
            }
        }
        val start = line().split(' ')
        require(start.size == 3 && start[0] in METHODS && start[1].startsWith("/"))
        val all = ArrayList<Pair<String, String>>()
        while (true) {
            val h = line()
            if (h.isEmpty()) break
            val colon = h.indexOf(':')
            require(colon > 0)
            all.add(h.substring(0, colon).trim() to h.substring(colon + 1).trim())
        }
        fun value(name: String) = all.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }
        val host = value("host").single().lowercase()
        require(HOST.matches(host))
        // A method override header would ask for another method than the one judged.
        val headers = all.filterNot { it.first.lowercase().let { n -> n in NOT_FORWARDED || (n.startsWith("x-") && "method" in n) } }
            .toMutableList()
        if (host in SIGNED_HOSTS) headers.add("Authorization" to "token $token")
        if (value("transfer-encoding").any { it.equals("chunked", ignoreCase = true) })
            return Request(start[0], host, start[1], headers, -1, Chunked(input))
        val length = value("content-length").singleOrNull()?.toLong() ?: 0
        require(length >= 0)
        return Request(start[0], host, start[1], headers, length, if (length == 0L) null else Limited(input, length))
    }

    private fun write(output: OutputStream, response: Response, headOnly: Boolean) {
        val head = StringBuilder("HTTP/1.1 ${response.status} ${response.reason}\r\n")
        for ((name, value) in response.headers) if (name.lowercase() !in NOT_RETURNED) head.append("$name: $value\r\n")
        // The body ends where the connection does.
        head.append("Connection: close\r\n\r\n")
        output.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        if (!headOnly) response.body?.use { it.copyTo(output) }
        output.flush()
    }

    private class Limited(input: InputStream, private var left: Long) : FilterInputStream(input) {
        override fun read(): Int = if (left <= 0) -1 else super.read().also { if (it >= 0) left-- else throw IOException("cut") }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = super.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw IOException("cut")
            left -= n
            return n
        }
        override fun close() = Unit
    }

    private class Chunked(private val source: InputStream) : InputStream() {
        private var left = 0L
        private var done = false

        private fun line(): String {
            val out = StringBuilder()
            while (true) {
                val b = source.read()
                if (b < 0 || out.length > 64) throw IOException("bad chunk")
                if (b == '\n'.code) return out.toString().trimEnd('\r')
                out.append(b.toChar())
            }
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (done) return -1
            if (left == 0L) {
                left = line().substringBefore(';').trim().toLongOrNull(16) ?: throw IOException("bad chunk")
                if (left == 0L) { while (line().isNotEmpty()) Unit; done = true; return -1 }
            }
            val n = source.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw IOException("cut")
            left -= n
            if (left == 0L) line()
            return n
        }
    }
}
