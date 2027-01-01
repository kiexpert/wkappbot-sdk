package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class OwnerSignInFlowTest {
    private val config = GitHubOwnerAuth.Config("Iv1.abcdef", 1, 2, setOf(7L))
    private val token = "ghu_" + "a".repeat(36)
    private fun saved(token: String = this.token, repo: String = "a/b", id: Long = 7, client: String = config.clientId,
                      issued: Long = 1_000, expires: Long = 20_000) =
        SignInCause.Companion.Saved(token, repo, id, client, issued, expires)

    @Test fun eachCauseHasItsOwnErrorAndNextStep() {
        fun cause(s: SignInCause.Companion.Saved, target: String? = "a/b") = SignInCause.of(s, config, target, 10_000)
        assertNull(cause(saved()))
        assertEquals(SignInCause.NOT_SIGNED_IN, cause(saved(token = "")))
        assertEquals(SignInCause.EXPIRED, cause(saved(expires = 9_000)))
        assertEquals(SignInCause.CONFIG_CHANGED, cause(saved(client = "Iv1.other00")))
        assertNull(cause(saved(id = 8))) // any enrolled id: the boundary is the installation and the owner's tick
        assertEquals(SignInCause.CONFIG_CHANGED, cause(saved(id = 0)))
        assertEquals(SignInCause.OTHER_REPOSITORY, cause(saved(repo = "a/c")))
        assertNull(cause(saved(repo = "a/c"), target = null))
        assertEquals(5, SignInCause.entries.map { it.code }.toSet().size)
        assertEquals(5, SignInCause.entries.map { it.message }.toSet().size)
        // Every answer leaves the sign-in to the owner unless asked: an AI reports it and goes on over its own connection.
        SignInCause.entries.forEach {
            assertTrue(it.code, "use your own GitHub connection" in it.message &&
                "run `wkappbot git login` only when the owner explicitly asks you to sign in or renew" in it.message)
            assertFalse(it.code, "do not run" in it.message)
        }
        assertEquals("a/c", SignInCause.OTHER_REPOSITORY.error("a/c").getString("enrolled_repository"))
        assertFalse(SignInCause.EXPIRED.error("a/c").has("enrolled_repository"))
        assertFalse(SignInCause.EXPIRED.error().toString().contains(token))
    }

    @Test fun nativeGitStillTakesATypedToken() {
        val pat = saved(token = "github_pat_x", client = "", id = 0, issued = 0, expires = 0)
        assertNull(SignInCause.of(pat, config, null, 10_000, patAllowed = true) { it.startsWith("github_pat_") })
        assertEquals(SignInCause.NOT_SIGNED_IN, SignInCause.of(pat, config, "a/b", 10_000))
    }

    @Test fun aLapsedSignInWhoseRenewalGitHubCouldNotDoWaitsAndNeverAsksTheOwner() {
        val lapsed = saved(expires = 9_000)
        assertEquals(SignInCause.EXPIRED, SignInCause.of(lapsed, config, "a/b", 10_000))
        val waiting = SignInCause.of(lapsed, config, "a/b", 10_000, renewPending = true)
        assertEquals(SignInCause.RENEW_LATER, waiting)
        assertEquals("github_sign_in_renew_later", waiting!!.error().getString("error"))
        assertFalse(waiting.error().toString().contains(token))
        assertNull(SignInCause.of(saved(), config, "a/b", 10_000, renewPending = true)) // a valid sign-in is untouched
    }

    @Test fun aPromptIsRaisedOnceUntilItEnds() {
        val ledger = OwnerPromptLedger()
        val id = ledger.raise()
        assertTrue(id != null)
        repeat(3) { assertNull(ledger.raise()) }
        ledger.end(id)
        assertTrue(ledger.raise() != null)
    }

    @Test fun anIssuedCodeSetsTheLifetimeAndAGrantRemovesTheLimit() {
        val ledger = OwnerPromptLedger()
        val id = ledger.raise()
        assertEquals(OwnerPromptLedger.UNOPENED_MS, ledger.timeoutMs())
        ledger.setPhase(id, OwnerPromptLedger.Phase.GITHUB_VERIFICATION_PENDING)
        assertTrue(ledger.timeoutMs(900)!! >= 900_000)
        ledger.setPhase(id, OwnerPromptLedger.Phase.REPOSITORY_SELECTION_REQUIRED)
        assertNull(ledger.timeoutMs())
        ledger.setPhase(id, OwnerPromptLedger.Phase.SAVING)
        assertNull(ledger.timeoutMs())
    }

    @Test fun eachEndingIsKeptApart() {
        val ledger = OwnerPromptLedger()
        fun lapse(prepare: (Long?) -> Unit): SignInOutcome? {
            val id = ledger.raise()
            prepare(id)
            ledger.end(id, lapsed = true)
            return ledger.lastOutcome
        }
        assertEquals(SignInOutcome.NEVER_OPENED, lapse {})
        assertEquals(SignInOutcome.NOT_STARTED, lapse { ledger.opened(it) })
        assertEquals(SignInOutcome.EXPIRED, lapse { ledger.setPhase(it, OwnerPromptLedger.Phase.GITHUB_VERIFICATION_PENDING) })
        assertEquals(SignInOutcome.DECLINED, lapse {
            ledger.opened(it)
            ledger.record(it, SignInOutcome.DECLINED)
        })
        assertEquals(SignInOutcome.FAILED, lapse { ledger.record(it, SignInOutcome.FAILED) })
        assertEquals("not_enrolled", ledger.status())
        assertEquals(SignInOutcome.entries.size, SignInOutcome.entries.map { it.wire }.toSet().size)
    }

    private fun session() = GitHubOwnerAuth.Session(token, 1, 2)
    private fun await(replies: MutableList<() -> GitHubOwnerAuth.Poll>, lifetime: Long = 900,
                      repositories: () -> List<GitHubOwnerAuth.Repo> = { emptyList() }): GitHubDevicePoll.End {
        var clock = 0L
        val last = replies.last()
        return GitHubDevicePoll.await(GitHubOwnerAuth.Challenge("AAAA-BBBB", "d".repeat(40), lifetime, 5),
            { (replies.removeFirstOrNull() ?: last)() }, { GitHubOwnerAuth.Access(repositories(), emptyMap(), null) }, { clock }, { clock += it }, { true })
    }

    /** The notification and the manifest entry are Android only, so both are read. */
    @Test fun theRequestNotificationOpensTheUnexportedEnrollmentScreen() {
        val prompt = java.io.File("src/main/java/kr/kivilab/appbot/GitHubOwnerPrompt.kt").readText()
        val raise = prompt.substringAfter("fun requestOwner(").substringBefore("fun grantArrived(")
        assertTrue("OwnerGitEnrollmentActivity::class.java" in raise)
        assertFalse("MainActivity::class.java" in prompt)
        assertTrue("PendingIntent.FLAG_IMMUTABLE" in prompt)
        val entry = java.io.File("src/main/AndroidManifest.xml").readText()
            .substringAfter("android:name=\".OwnerGitEnrollmentActivity\"").substringBefore("/>")
        assertTrue("android:exported=\"false\"" in entry)
        assertFalse("intent-filter" in entry)
    }

    @Test fun aNetworkBlipDoesNotEndTheFlow() {
        var listings = 0
        val end = await(mutableListOf({ throw IOException("offline") }, { throw GitHubUnavailable() },
            { GitHubOwnerAuth.Poll.Pending }, { GitHubOwnerAuth.Poll.Granted(session()) },
            { error("the granted code is never polled again") })) {
            if (++listings == 1) throw IOException("offline")
            listOf(GitHubOwnerAuth.Repo(7, "a/b"))
        }
        assertEquals("a/b", (end as GitHubDevicePoll.End.Granted).access.repositories.single().fullName)
        assertEquals(2, listings)
    }

    @Test fun retriesStopWithTheCodeAndARefusalIsFinal() {
        assertEquals(GitHubDevicePoll.End.Expired, await(mutableListOf({ throw IOException("offline") }), lifetime = 30))
        assertEquals(GitHubDevicePoll.End.Declined, await(mutableListOf({ GitHubOwnerAuth.Poll.Denied })))
        assertTrue(runCatching { await(mutableListOf({ error("GitHub authorization could not be completed") })) }.isFailure)
    }


    @Test fun aWriteThatCannotWorkIsAnsweredBeforeAnyCardAndAnEnrolledOneGoesOn() {
        var looked = 0
        fun gate(cause: SignInCause?, oauth: Boolean = false, mayAsk: Boolean = true, release: Boolean = true) =
            OwnerSignInGate.answer(release, oauth, mayAsk, { looked++; cause }, { "a/c" })
        // McpServer returns a non-null answer at once, so no consent card follows it. The gate has no way to raise a prompt.
        for (cause in listOf(SignInCause.NOT_SIGNED_IN, SignInCause.EXPIRED)) {
            val answer = gate(cause)!!
            assertEquals(cause.code, answer.getString("error"))
            assertFalse(answer.getBoolean("ok"))
        }
        assertEquals("a/c", gate(SignInCause.OTHER_REPOSITORY, oauth = true)!!.getString("enrolled_repository"))
        assertFalse(gate(SignInCause.OTHER_REPOSITORY)!!.has("enrolled_repository"))
        assertEquals("github_app_config_changed", gate(SignInCause.CONFIG_CHANGED)!!.getString("error"))
        assertNull(gate(null, oauth = true)) // enrolled: the call is unchanged
        looked = 0
        assertNull(gate(SignInCause.NOT_SIGNED_IN, mayAsk = false)) // an unknown caller learns nothing
        assertNull(gate(SignInCause.NOT_SIGNED_IN, release = false))
        assertEquals(0, looked)
    }
}
