package kr.kivilab.appbot

import org.json.JSONObject
import java.io.File

/**
 * The phone's own claude road behind `--model claude*`. It lives on the app side of [McpBackend], so the shared
 * dispatcher stays free of phone-only types and still compiles on the JVM host.
 */
internal class ClaudeLocal(
    private val files: File,
    /** PATH (with `bash` in it), SHELL and TMPDIR for the claude process. */
    private val shell: () -> Map<String, String?>,
) {
    private fun program() = File(files, "claude/claude")

    /**
     * Ready means a program file is present (the app copy or the home copy); sign-in is only known after a run because
     * no status command of the Android build is verified yet. When not ready, `--model claude` falls back to a paired AI
     * named Claude if one is connected (the existing paired path), else the local road answers `claude_not_installed`.
     */
    fun ready(): Boolean = !Distribution.PLAY && present() != null

    private fun present(): File? = listOf(program(), File(ExecTool.home(files), "claude/claude")).firstOrNull { it.isFile }

    /** Starts one sector and returns its receipt; the answer comes later through [deliver] under the sector id. */
    fun start(model: String, brief: String, deliver: (String) -> Unit): JSONObject {
        val home = ExecTool.home(files)
        val dispatch = ClaudeDispatch(
            play = Distribution.PLAY,
            program = program(),
            workRoot = File(files, "claude/work"),
            home = home,
            // The child never inherits an Anthropic/Claude credential variable from the app's own environment.
            run = { argv, cwd, h, ms ->
                AgyRuntime.run(argv, cwd, h, ms, null, env = ClaudeCommand.cleanEnv(shell()))
                    .let { ClaudeRun(it.exit, it.output, it.timedOut) }
            },
            deliver = deliver,
            alternate = File(home, "claude/claude"),
            // The family PreToolUse hook (wk-family-hook.sh + FamilyHookSetup) wires agy and codex only; Claude Code's
            // settings-hook format is not wired or verified yet, so a claude sector refuses instead of running unwired.
            hooks = { FamilyHookResult.NotReady("the claude PreToolUse hook is not wired on this phone yet, so no claude sector runs unwired; " +
                "see android-appbot/docs/claude-cli.md (the binary is installed separately with Agent.cmd --model claude --install)") },
        )
        var reply: JSONObject? = null
        dispatch.start(model, brief) { r ->
            reply = when (r) {
                is ClaudeDispatch.Reply.Started -> JSONObject().put("ok", true).put("sectorId", r.sector).put("to", "claude")
                    .put("state", "running").put("note", "the answer returns through ai_recv")
                is ClaudeDispatch.Reply.Refused -> AgyLocal.failed(r.code, r.message)
            }
        }
        return reply ?: AgyLocal.failed("claude_unavailable", "the claude road gave no answer")
    }

    /**
     * The opt-in installer behind `Agent.cmd --model claude --install` (optionally `--version X` to pin the wrapper
     * release): reads the official npm registry metadata and either refuses at once with a named reason (no Android
     * native build is published) or downloads, checks the sha512 integrity and installs `claude`. A failure carries a
     * code and one plain sentence, never a secret. One install at a time ([ClaudeRuntime.install] is synchronized).
     */
    fun install(version: String? = null): JSONObject {
        if (Distribution.PLAY)
            return AgyLocal.failed("not_available_in_this_build", "the Google Play build does not install a local claude CLI")
        present()?.let {
            return JSONObject().put("ok", true).put("installed", true).put("alreadyPresent", true).put("state", "ready")
        }
        val result = try {
            ClaudeRuntime.install(program(), version)
        } catch (e: Exception) {
            AgyRelease.Installed.Failed("install_failed_${e.javaClass.simpleName}")
        }
        return when (result) {
            is AgyRelease.Installed.Ok ->
                JSONObject().put("ok", true).put("installed", true).put("bytes", result.bytes).put("state", "ready")
            is AgyRelease.Installed.Failed -> AgyLocal.failed(result.code, ClaudeRelease.describe(result.code))
        }
    }
}
