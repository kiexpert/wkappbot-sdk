package kr.kivilab.appbot

import kr.kivilab.appbot.guard.LiteShellGate
import org.json.JSONObject
import java.io.File

/**
 * The phone's own agy road behind `--model agy*`. It lives on the app side of [McpBackend], so the shared dispatcher stays free of
 * phone-only types and still compiles on the JVM host.
 */
internal class AgyLocal(
    private val files: File,
    private val assetText: (String) -> String?,
    private val appVersion: () -> String?,
    /** How the family hook asks the app about a command too long for its shell gate (JudgeBroker). */
    private val judge: () -> Map<String, String>,
    /** PATH (with `bash` in it), SHELL and TMPDIR for agy and what it starts. */
    private val shell: () -> Map<String, String?>,
) {
    /** Starts one sector and returns its receipt; the answer comes later through [deliver] under the sector id. */
    fun start(model: String, brief: String, deliver: (String) -> Unit): JSONObject {
        val home = ExecTool.home(files)
        val agy = AgyDispatch(
            play = Distribution.PLAY,
            program = File(files, "agy/antigravity"),
            workRoot = File(files, "agy/work"),
            home = home,
            install = { AgyRuntime.install(it) },
            run = { argv, cwd, h, ms, watch -> AgyRuntime.run(argv, cwd, h, ms, watch, env = shell() + judge()) },
            deliver = deliver,
            alternate = File(home, "agy/antigravity"),
            hooks = { hooks(home) },
            proof = AgyProof(
                store = File(files, "agy/${AgyProof.STORE_NAME}"),
                hookLog = File(files, "agy/${AgyProof.LOG_NAME}"),
                appVersion = appVersion(),
                hookFiles = listOf(
                    File(files, "agy/${FamilyHookSetup.SCRIPT_NAME}"),
                    File(files, "agy/$GATE"),
                    File(files, "agy/${LiteShellGate.COMPANION}"),
                    File(home, ".gemini/config/hooks.json"),
                ),
            ),
        )
        var reply: JSONObject? = null
        agy.start(model, brief) { r ->
            reply = when (r) {
                is AgyDispatch.Reply.Started -> JSONObject().put("ok", true).put("sectorId", r.sector).put("to", "agy")
                    .put("state", "running").put("note", "the answer returns through ai_recv")
                is AgyDispatch.Reply.NeedsLogin -> failed("needs_login", AgyCommand.NEEDS_LOGIN_LINE)
                is AgyDispatch.Reply.Refused -> failed(r.code, r.message)
            }
        }
        return reply ?: failed("agy_unavailable", "the agy road gave no answer")
    }

    /** The agy and codex PreToolUse hook. The bundled gate and script are written under the app files, then merged and read back. */
    private fun hooks(home: File): FamilyHookResult {
        val script = assetText(FamilyHookSetup.SCRIPT_NAME)
            ?: return FamilyHookResult.NotReady("${FamilyHookSetup.SCRIPT_NAME} is not in this build")
        val gate = assetText(GATE) ?: return FamilyHookResult.NotReady("the shell gate is not in this build")
        // the gate sources this reader from beside itself; without it only the first 2000 bytes would be judged
        val reader = assetText(LiteShellGate.COMPANION)
            ?: return FamilyHookResult.NotReady("the shell gate's companion is not in this build")
        val gateFile = File(files, "agy/$GATE")
        try {
            gateFile.parentFile?.mkdirs()
            File(files, "agy/${LiteShellGate.COMPANION}").writeText(reader, Charsets.UTF_8)
            gateFile.writeText(gate, Charsets.UTF_8)
        } catch (e: java.io.IOException) {
            return FamilyHookResult.NotReady("the shell gate could not be written: ${e.message}")
        }
        return FamilyHookSetup.ensureReady(
            FamilyHookPaths(
                hookScript = File(files, "agy/${FamilyHookSetup.SCRIPT_NAME}"),
                shellGate = gateFile,
                workDir = File(files, "agy/work"),
                agyHooksJson = File(home, ".gemini/config/hooks.json"),
                codexHooksJson = File(home, ".codex/hooks.json"),
            ),
            script,
        )
    }

    companion object {
        private const val GATE = "wkharness-lite.sh"
        fun failed(code: String, message: String): JSONObject =
            JSONObject().put("ok", false).put("error", code).put("message", message)
    }
}
