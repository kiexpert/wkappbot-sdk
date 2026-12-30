package kr.kivilab.appbot

import android.content.SharedPreferences
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner Git -> bundled `exec gh` bridge: the saved token reaches only the gh child's own environment, an expiry is
 * renewed once through [OwnerGitWorkspace.renewIfDue], a missing or failed sign-in gives a fixed code and no token,
 * and no rule, message or file ever carries the token.
 */
class ExecGhOwnerAuthTest {
    private val config = GitHubOwnerAuth.Config("Iv1.test", 11, 22, setOf(1))
    private val token = "ghu_" + "a".repeat(36)
    private val fresh = "ghu_" + "z".repeat(36)
    private val pat = "github_pat_" + "p".repeat(40)

    /** An in-memory store; [failures] commits are refused first. */
    private class Store(var failures: Int = 0) : SharedPreferences {
        val values = linkedMapOf<String, Any?>()
        override fun getAll() = values
        override fun getString(key: String, default: String?) = values[key] as String? ?: default
        override fun getStringSet(key: String, default: MutableSet<String>?) = default
        override fun getInt(key: String, default: Int) = values[key] as Int? ?: default
        override fun getLong(key: String, default: Long) = values[key] as Long? ?: default
        override fun getFloat(key: String, default: Float) = default
        override fun getBoolean(key: String, default: Boolean) = values[key] as Boolean? ?: default
        override fun contains(key: String) = key in values
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            val changes = mutableListOf<() -> Unit>()
            private fun change(block: () -> Unit) = apply { changes += block }
            override fun putString(key: String, value: String?) = change { values[key] = value }
            override fun putStringSet(key: String, value: MutableSet<String>?) = change { values[key] = value }
            override fun putInt(key: String, value: Int) = change { values[key] = value }
            override fun putLong(key: String, value: Long) = change { values[key] = value }
            override fun putFloat(key: String, value: Float) = change { values[key] = value }
            override fun putBoolean(key: String, value: Boolean) = change { values[key] = value }
            override fun remove(key: String) = change { values.remove(key) }
            override fun clear() = change { values.clear() }
            override fun commit(): Boolean {
                if (failures > 0) { failures--; return false }
                changes.forEach { it() }
                return true
            }
            override fun apply() { commit() }
        }
    }

    private fun signedIn(expires: Long, tokenValue: String = token, refreshToken: String = "ghr_" + "b".repeat(60),
                         client: String = config.clientId, repo: String? = "octo/demo", id: Long = 1) = Store().apply {
        values.putAll(mapOf("token" to tokenValue, "githubClient" to client, "issued" to expires - 28_800_000L,
            "expires" to expires, "refresh" to refreshToken, "refreshExpires" to expires + 1_000_000L))
        if (repo != null) values.putAll(mapOf("repo" to repo, "githubRepoId" to id, "branch" to "main",
            "exactBranch" to true, "lease" to "00000000-0000-0000-0000-000000000001"))
    }

    private fun auth(reply: () -> JSONObject) = GitHubOwnerAuth(config) { reply() }

    private fun appSources(): List<File> = File("src/main/java/kr/kivilab/appbot").walkTopDown()
        .filter { it.extension == "kt" }.toList()

    private fun source(name: String): String = appSources().first { it.name == name }.readText()

    /** Runs one real child under [env] on this host and returns what `printenv` printed. */
    private fun runEnv(env: Map<String, String?>, command: String): String {
        val dir = Files.createTempDirectory("exec-gh-env").toFile()
        val out = ShellProcess.run(listOf("/bin/sh", "-c", command), dir, env, 10_000, {})
        return out.optString("stdout")
    }

    @Test fun aValidOwnerGitTokenGoesOnlyIntoTheDirectGhEnvironment() {
        val now = System.currentTimeMillis()
        val store = signedIn(now + 3_600_000L)
        var renewals = 0
        val auth = auth { renewals++; throw AssertionError("a renewal was not due") }
        val result = OwnerGitWorkspace.execGhAuth(store, config, auth, now, 1_000_000L)
        assertTrue("$result", result is ExecGhAuth.Result.Granted)
        assertEquals(token, (result as ExecGhAuth.Result.Granted).token)
        assertEquals(0, renewals)

        // A base environment that even carries an inherited value: the gh child gets the saved token pair.
        val base: Map<String, String?> = mapOf("HOME" to "/home/x", "PATH" to "/usr/bin:/bin",
            ExecGhAuth.GH_TOKEN to "inherited-leak", ExecGhAuth.GITHUB_TOKEN to "inherited-leak")
        val gh = ExecGhAuth.ghEnvironment(base, result.token)
        assertEquals(token, gh[ExecGhAuth.GH_TOKEN])
        assertEquals(token, gh[ExecGhAuth.GITHUB_TOKEN])
        assertEquals("/home/x", gh["HOME"])
        val ghPrinted = runEnv(gh, "printenv")
        assertTrue(ghPrinted, ghPrinted.lines().contains("GH_TOKEN=$token"))
        assertTrue(ghPrinted, ghPrinted.lines().contains("GITHUB_TOKEN=$token"))

        // Every other launch: both are removed, even when the base map carried one.
        val shell = ExecGhAuth.ghEnvironment(base, null)
        assertNull(shell[ExecGhAuth.GH_TOKEN])
        assertNull(shell[ExecGhAuth.GITHUB_TOKEN])
        val shellPrinted = runEnv(shell, "printenv")
        assertFalse(shellPrinted, shellPrinted.contains("GH_TOKEN="))
        assertFalse(shellPrinted, shellPrinted.contains("GITHUB_TOKEN="))
        assertFalse(shellPrinted, shellPrinted.contains(token))
        assertFalse(shellPrinted, shellPrinted.contains("inherited-leak"))
    }

    @Test fun generalShellsPythonAndNodeGetNoTokenInTheirEnvironment() {
        val base: Map<String, String?> = mapOf("HOME" to "/home/x", "PATH" to "/usr/bin:/bin",
            ExecGhAuth.GH_TOKEN to token, ExecGhAuth.GITHUB_TOKEN to token)
        for (command in listOf("env", "printenv")) {
            val printed = runEnv(ExecGhAuth.processEnvironment(base), command)
            assertFalse(command, printed.contains(token))
            assertFalse(command, printed.lines().any { it.startsWith("GH_TOKEN=") || it.startsWith("GITHUB_TOKEN=") })
        }
        // python3, node and wasm share one spawn point: it clears both variables from the environment it inherits.
        val runtime = source("RuntimeHost.kt")
        assertTrue(runtime, runtime.contains("ExecGhAuth.clear(builder.environment())"))
        // `exec bash -c` / `sh` build a cleared environment and never take a token parameter.
        val shell = source("ShellTool.kt")
        val run = shell.substring(shell.indexOf("fun run(ctx: Context"), shell.indexOf("Runs one program with its arguments directly"))
        assertTrue(run.contains("ExecGhAuth.processEnvironment(base)"))
        assertFalse(run.contains("ghToken"))
        val agent = shell.substring(shell.indexOf("fun childEnvironment"), shell.indexOf("fun shell("))
        assertTrue(agent.contains("ExecGhAuth.processEnvironment"))
        // One launcher takes a token at all, and only the bundled gh call in ExecTool.runBundled passes it.
        assertEquals(listOf("ExecTool.kt"), appSources().flatMap { f ->
            f.readLines().filter { "ShellTool.runProgram(" in it && "fun " !in it }.map { f.name } })
        val bundled = source("ExecTool.kt").let { it.substring(it.indexOf("fun runBundled("), it.indexOf("fun runWasm(")) }
        assertTrue(bundled, bundled.contains("ShellTool.runProgram(ctx, program.path, b.args, dir, TIMEOUT_SEC, ghToken = ghToken)"))
        assertTrue(bundled, bundled.indexOf("if (b.name == \"gh\")") in 0 until bundled.indexOf("ShellTool.runProgram("))
    }

    @Test fun anExpiryWithinTenMinutesRenewsOnceThroughRenewIfDueAndUsesTheNewToken() {
        val now = System.currentTimeMillis()
        val store = signedIn(now + 5 * 60_000L, refreshToken = "ghr_" + "r".repeat(60))
        var renewals = 0
        val nextRefresh = "ghr_" + "s".repeat(60)
        val auth = auth {
            renewals++
            JSONObject("""{"access_token":"$fresh","expires_in":28800,"scope":"","token_type":"bearer",
                "refresh_token":"$nextRefresh","refresh_token_expires_in":1000}""")
        }
        val result = OwnerGitWorkspace.execGhAuth(store, config, auth, now, 1_000_000L)
        assertEquals(1, renewals)
        assertTrue("$result", result is ExecGhAuth.Result.Granted)
        assertEquals(fresh, (result as ExecGhAuth.Result.Granted).token)
        assertEquals(fresh, store.values["token"])
        assertEquals(nextRefresh, store.values["refresh"])
    }

    @Test fun noSignInOrAFailedRenewalInjectsNoTokenAndAnswersASafeCode() {
        val now = System.currentTimeMillis()
        val noRenew: () -> JSONObject = { throw AssertionError("must not renew") }

        val notEnrolled = OwnerGitWorkspace.execGhAuth(Store(), config, auth(noRenew), now, 1_000_000L)
        assertTrue("$notEnrolled", notEnrolled is ExecGhAuth.Result.Refused)
        assertEquals("not_enrolled", (notEnrolled as ExecGhAuth.Result.Refused).code)
        assertTrue(notEnrolled.message.contains("wkappbot git login"))
        val notEnrolledAnswer = ExecGhAuth.refusalAnswer(notEnrolled)
        assertFalse(notEnrolledAnswer.getBoolean("ok"))
        assertEquals("not_enrolled", notEnrolledAnswer.getString("error"))
        assertFalse(notEnrolledAnswer.toString().contains("ghu_"))

        // GitHub refused the renewal: the stored sign-in stays, the answer says to sign in again.
        val expiredStore = signedIn(now - 1_000L, refreshToken = "ghr_" + "e".repeat(60))
        val refused = OwnerGitWorkspace.execGhAuth(expiredStore, config,
            auth { JSONObject("""{"error":"bad_refresh_token"}""") }, now, 1_000_000L)
        assertTrue("$refused", refused is ExecGhAuth.Result.Refused)
        assertEquals("github_sign_in_expired", (refused as ExecGhAuth.Result.Refused).code)
        assertTrue(refused.message.contains("wkappbot git login"))
        assertEquals(token, expiredStore.values["token"])
        assertFalse(ExecGhAuth.refusalAnswer(refused).toString().contains(token))

        // GitHub unreachable: the saved sign-in stays, the answer says to repeat shortly, no token is handed out.
        val downStore = signedIn(now - 1_000L, refreshToken = "ghr_" + "n".repeat(60))
        val down = OwnerGitWorkspace.execGhAuth(downStore, config, auth { throw IOException("down") }, now, 1_000_000L)
        assertTrue("$down", down is ExecGhAuth.Result.Refused)
        assertEquals("github_sign_in_renew_later", (down as ExecGhAuth.Result.Refused).code)
        assertEquals(token, downStore.values["token"])

        // A store written by another app configuration is not used either.
        val otherConfig = signedIn(now + 3_600_000L, client = "Iv1.other")
        val changed = OwnerGitWorkspace.execGhAuth(otherConfig, config, auth(noRenew), now, 1_000_000L)
        assertEquals("github_app_config_changed", (changed as ExecGhAuth.Result.Refused).code)
    }

    @Test fun aLegacyPatEnrollmentIsGrantedOnlyWithARepositoryAndNeverRenews() {
        val now = System.currentTimeMillis()
        val noRenew: () -> JSONObject = { throw AssertionError("a PAT is never renewed") }
        val granted = OwnerGitWorkspace.execGhAuth(signedIn(now - 86_400_000L, tokenValue = pat), config, auth(noRenew), now, 1_000_000L)
        assertTrue("$granted", granted is ExecGhAuth.Result.Granted)
        assertEquals(pat, (granted as ExecGhAuth.Result.Granted).token)
        val unbound = OwnerGitWorkspace.execGhAuth(signedIn(now - 86_400_000L, tokenValue = pat, repo = null), config, auth(noRenew), now, 1_000_000L)
        assertTrue("$unbound", unbound is ExecGhAuth.Result.Refused)
        assertEquals("not_enrolled", (unbound as ExecGhAuth.Result.Refused).code)
    }

    @Test fun credentialDumpsAndCredentialWritingAuthSubcommandsAreRefusedWithoutEchoingArguments() {
        val secret = "ghp_" + "S".repeat(36)
        val refused = listOf(
            listOf("auth", "token"),
            listOf("auth", "token", "-h", "github.com"),
            listOf("-R", "octo/demo", "auth", "token"),
            listOf("-h", "github.com", "auth", "token"),
            listOf("--hostname", "github.com", "auth", "status", "--show-token"),
            listOf("--repo", "octo/demo", "auth", "git-credential", "get"),
            listOf("auth", "status", "--show-token"),
            listOf("auth", "status", "-t"),
            listOf("auth", "status", "--show-token=true"),
            listOf("auth", "status", "--show-token=$secret"),
            listOf("auth", "-h", "github.com", "token"),
            listOf("auth", "login"),
            listOf("auth", "login", "--with-token"),
            listOf("auth", "refresh"),
            listOf("auth", "setup-git"),
            listOf("auth", "token", secret),
        )
        for (args in refused) {
            val why = ExecGhAuth.argsRefusal(args)
            assertNotNull("$args", why)
            assertFalse("$args -> $why", why!!.contains(secret))
            assertFalse("$args -> $why", why.contains("ghp_"))
            val answer = ExecGhAuth.credentialAnswer(why)
            assertFalse(answer.getBoolean("ok"))
            assertEquals("gh_credential_refused", answer.getString("error"))
            assertFalse(answer.toString().contains(secret))
        }
        val allowed = listOf(
            listOf("auth", "status"),
            listOf("auth", "status", "--show-token=false"),
            listOf("auth", "logout"),
            listOf("auth", "--help"),
            listOf("pr", "list", "--repo", "octo/demo"),
            listOf("pr", "view", "7", "--repo", "octo/demo"),
            listOf("api", "repos/octo/demo/issues/7/comments", "-f", "body=$secret"),
            listOf("issue", "view", "1432"),
            listOf("run", "view", "123", "--repo", "octo/demo"),
        )
        for (args in allowed) assertNull("$args", ExecGhAuth.argsRefusal(args))
    }

    @Test fun informationalInvocationsRunWithoutSignInAndTheBridgeWiringKeepsTheTokenOutOfFilesAndMessages() {
        for (args in listOf(listOf("--version"), listOf("--help"), listOf("version"), listOf("help", "pr"),
            listOf("pr", "list", "--help"))) assertTrue("$args", ExecGhAuth.informational(args))
        for (args in listOf(listOf("pr", "list"), listOf("auth", "status"), listOf("api", "user"),
            listOf("repo", "view", "octo/demo"))) assertFalse("$args", ExecGhAuth.informational(args))

        // Wiring order in runBundled: credential rules first, then Owner Git resolution, only then the program launch.
        val bundled = source("ExecTool.kt").let { it.substring(it.indexOf("fun runBundled("), it.indexOf("fun runWasm(")) }
        val rules = bundled.indexOf("ExecGhAuth.argsRefusal(b.args)")
        val resolve = bundled.indexOf("OwnerGitWorkspace.execGhAuth(ctx)")
        val launch = bundled.indexOf("ShellTool.runProgram(")
        assertTrue("$rules $resolve $launch", rules in 0 until resolve && resolve < launch)
        assertTrue(bundled.contains("is ExecGhAuth.Result.Refused -> return ExecGhAuth.refusalAnswer(auth)"))
        assertTrue(bundled.contains("is ExecGhAuth.Result.Granted -> ghToken = auth.token"))
        assertTrue(bundled.contains("ExecGhAuth.Result.Off -> ghToken = null"))
        assertTrue(bundled.contains("if (!ExecGhAuth.informational(b.args))"))

        // No plaintext token file: the bridge rules touch no file, log nothing, and name no hosts file.
        val rule = source("ExecGhAuth.kt")
        for (forbidden in listOf("hosts.yml", "File(", "writeText", "writeBytes", "outputStream", "Log.", "println")) {
            assertFalse(forbidden, rule.contains(forbidden))
        }
        val workspace = source("OwnerGitWorkspace.kt")
        val bridge = workspace.substring(workspace.indexOf("fun execGhAuth(ctx: Context)"), workspace.indexOf("private fun enrolledIds"))
        for (forbidden in listOf("hosts.yml", "writeText", "writeBytes", "outputStream", "Log.", "println", "putString(\"token\"")) {
            assertFalse(forbidden, bridge.contains(forbidden))
        }
        // A gh home used for the run gets no config or hosts file from the bridge environment itself.
        val home = Files.createTempDirectory("exec-gh-home").toFile()
        val env = ExecGhAuth.ghEnvironment(mapOf("HOME" to home.path, "XDG_CONFIG_HOME" to File(home, ".config").path), token)
        assertEquals(token, env[ExecGhAuth.GH_TOKEN])
        assertTrue(home.walkTopDown().filter { it != home }.toList().isEmpty())
        assertFalse(File(home, ".config/gh/hosts.yml").exists())
    }
}
