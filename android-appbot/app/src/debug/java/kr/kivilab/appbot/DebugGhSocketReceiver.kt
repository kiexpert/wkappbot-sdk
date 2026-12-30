package kr.kivilab.appbot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

/**
 * Debug builds only, for the emulator rows: runs the bundled gh on the sign-in road with a token that opens nothing, so
 * GitHub's own "Bad credentials" shows that the config key, the socket, the peer check and the signing all work.
 */
class DebugGhSocketReceiver : BroadcastReceiver() {
    /** The same device's way out without our socket: each address by itself, then the app's ordinary HTTPS road. */
    private fun control(): String {
        val each = runCatching {
            InetAddress.getAllByName("api.github.com").joinToString("; ") { address ->
                val tried = runCatching { Socket().use { it.connect(InetSocketAddress(address, 443), 5_000) } }
                "${address.hostAddress} ${tried.fold({ "connected" }, { "${it.javaClass.simpleName}: ${it.message}" })}"
            }
        }.getOrElse { "no address: ${it.javaClass.simpleName}: ${it.message}" }
        val https = runCatching {
            val c = URL("https://api.github.com/zen").openConnection() as HttpURLConnection
            c.connectTimeout = 10_000
            "HTTP ${c.responseCode}"
        }.getOrElse { "${it.javaClass.simpleName}: ${it.message}" }
        return "CONTROL api.github.com:443 direct: $each | HttpsURLConnection: $https"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val done = goAsync()
        Thread {
            val out = File(app.filesDir, "gh-socket.txt")
            val text = runCatching {
                val gh = RuntimeHost.bundledTool(app, "gh") ?: error("this build ships no gh")
                control() + "\n" + listOf(listOf("api", "user"), listOf("api", "graphql", "-f", "query=query{viewer{login}}")).joinToString("\n") {
                    ShellTool.runProgram(app, gh.path, it, ExecTool.workDir(app), 40, ghToken = "appbot-ci-dummy")
                }
            }.getOrElse { control() + "\nfailed: ${it.message}" }
            out.writeText(text + "\nEND\n")
            done.finish()
        }.start()
    }
}
