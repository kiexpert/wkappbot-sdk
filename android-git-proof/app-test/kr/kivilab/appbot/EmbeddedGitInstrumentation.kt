package kr.kivilab.appbot

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

/** Debug CI only: exercise the real authenticated MCP service, with no external app or tunnel. */
class EmbeddedGitInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val report = Bundle()
        try {
            val app = targetContext
            val token = ClientSessions.ensureAtLeastOne(app).first().token
            val activity = startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            runOnMainSync { activity.startForegroundService(Intent(app, McpServer::class.java)) }
            val port = McpServer.PORT
            var listening = false
            for (i in 0 until 60) {
                listening = runCatching {
                    Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) }
                }.isSuccess
                if (listening) break
                Thread.sleep(100)
            }
            check(listening) { "loopback MCP service did not start" }
            fun call(args: List<String>, authorized: Boolean = true): Pair<Int, JSONObject> {
                val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call")
                    .put("params", JSONObject().put("name", "wkappbot_cli")
                        .put("arguments", JSONObject().put("args", JSONArray(args))))
                val conn = URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.connectTimeout = 3000
                    conn.readTimeout = 10000
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    if (authorized) conn.setRequestProperty("Authorization", "Bearer $token")
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    val result = if (code == 200) JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                        .getJSONObject("result") else JSONObject()
                    return code to result
                } finally { conn.disconnect() }
            }

            fun read(verb: String): String {
                val (code, result) = call(listOf("git", verb))
                check(code == 200 && !result.optBoolean("isError", true)) { "git $verb failed: $result" }
                val reply = JSONObject(result.getJSONArray("content").getJSONObject(0).getString("text"))
                check(reply.getBoolean("ok") && reply.getString("backend") == "android-libgit2")
                return reply.getString("output")
            }
            check(call(listOf("git", "status"), authorized = false).first == 401)
            check(read("status").contains("0100\ttracked.txt"))
            check(read("status").contains("0080\tuntracked.txt"))
            check(read("log").contains("Synthetic test commit"))
            check(read("diff").contains("\n-before\n+after\n"))
            for (argv in listOf(listOf("git", "status", "/sdcard"), listOf("git", "push"),
                listOf("git", "diff", "https://example.invalid"))) {
                val (code, result) = call(argv)
                check(code == 200 && result.optBoolean("isError")) { "unexpected acceptance: $argv" }
            }
            report.putString("stream", "\nPASS: authenticated WKAppBot git status/log/diff used JNI; unauthenticated and unsupported arguments rejected\n")
            finish(Activity.RESULT_OK, report)
        } catch (failure: Throwable) {
            report.putString("stream", "\nFAIL: embedded Git MCP proof: ${failure.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED, report)
        }
    }
}
