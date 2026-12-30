package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class GitHubNoticeTest {
    private var now = 0L
    private val box = AiMailbox { now }
    private fun body(number: Int = 7, to: String = "\"alice\"", kind: String = "review_request") =
        """{"kind":"$kind","repo":"o/r","number":$number,"event":"pull_request","action":"opened",
            "url":"https://evil.example/pull/$number","to":[$to],"title":"Fix \"it\"\nnow","body":"never shown"}"""

    @Test fun onlyTheNamedRecipientGetsOneLineBuiltFromFacts() {
        box.seen("a", "alice"); box.seen("b", "bob")
        assertEquals(200, GitHubNotice.deliver(body(), box))
        val notes = box.receive("a")
        assertEquals(listOf("GitHub review_request: o/r#7 (pull_request opened) https://github.com/o/r/pull/7 title (data): \"Fix it now\""), notes.map { it.text })
        assertEquals("review_request", notes[0].kind)
        assertTrue(box.receive("b").isEmpty())
        assertEquals(404, GitHubNotice.deliver(body(to = "\"carol\""), box))
        assertEquals(400, GitHubNotice.deliver(body(number = 0), box))
        assertEquals(400, GitHubNotice.deliver(body(kind = "task_done"), box))
    }

    @Test fun aCloseRightAfterACommentIsNotSwallowed() {
        box.seen("a", "alice")
        fun send(event: String, action: String) = GitHubNotice.deliver(
            body(kind = "github").replace("\"pull_request\"", "\"$event\"").replace("\"opened\"", "\"$action\""), box)
        send("issue_comment", "created"); send("pull_request", "closed"); send("pull_request", "closed")
        assertEquals(2, box.pending("a"))
    }

    @Test fun oneTopicWithinAMinuteIsToldOnceAndTheQueueIsCapped() {
        box.seen("a", "alice")
        GitHubNotice.deliver(body(), box); GitHubNotice.deliver(body(), box)
        assertEquals(1, box.pending("a"))
        now += AiMailbox.JOIN_MS + 1
        GitHubNotice.deliver(body(), box)
        assertEquals(2, box.pending("a"))
        for (n in 100 until 140) GitHubNotice.deliver(body(number = n), box)
        assertEquals(AiMailbox.MAX_OUTSIDE, box.pending("a"))
        assertTrue(box.receive("a").last().text.contains("o/r#139"))
    }
}
