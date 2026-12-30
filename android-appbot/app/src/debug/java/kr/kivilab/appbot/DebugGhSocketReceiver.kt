package kr.kivilab.appbot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.File

/**
 * Debug builds only, for the emulator rows: runs the bundled gh on the sign-in road with a token that opens nothing, so
 * GitHub's own "Bad credentials" shows that the config key, the socket, the peer check and the signing all work.
 */
class DebugGhSocketReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val done = goAsync()
        Thread {
            val out = File(app.filesDir, "gh-socket.txt")
            val text = runCatching {
                val gh = RuntimeHost.bundledTool(app, "gh") ?: error("this build ships no gh")
                listOf(listOf("api", "user"), listOf("api", "graphql", "-f", "query=query{viewer{login}}")).joinToString("\n") {
                    ShellTool.runProgram(app, gh.path, it, ExecTool.workDir(app), 40, ghToken = "appbot-ci-dummy")
                }
            }.getOrElse { "failed: ${it.message}" }
            out.writeText(text + "\nEND\n")
            done.finish()
        }.start()
    }
}
