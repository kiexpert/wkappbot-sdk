package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GitHubIssueDetailsTest {
    private fun wire(x: JSONObject) = GitHubCoreReads.Wire(200,bytes=x.toString().toByteArray())
    private fun row(number: Int = 7, repo: String = "a/b") = JSONObject().put("number",number)
        .put("title","Report").put("repository_url","https://api.github.com/repos/$repo")
        .put("html_url","https://github.com/$repo/issues/$number")
    @Test fun namedAndUrlUseSameCli() {
        val expected=listOf("git","issue","view","a/b","7")
        for(ref in listOf("https://github.com/a/b/pull/47", "https://api.github.com/repos/a/b")) {
            val input=JSONObject().put("issue_number",7).put("repository_url",ref).put("repository_id",JSONObject.NULL)
            assertEquals(expected,GitHubIssueDetails.argv(input))
        }
        assertEquals(expected,GitHubIssueDetails.argv(JSONObject().put("issue_number",7).put("repository_full_name","a/b")))
    }
    @Test fun badSelectorsFailBeforeRead() {
        val n=JSONObject().put("issue_number",7)
        for (ref in listOf("https://github.com.example/a/b","https://u@github.com/a/b",
            "https://github.com:44/a/b", "https://github.com/a/%2e%2e", "https://github.com/a/..")) {
            assertNull(GitHubIssueDetails.argv(n.put("repository_url",ref)))
        }
        assertNull(GitHubIssueDetails.argv(n.put("repository_url","https://github.com/a/b").put("repository_id",7)))
        assertNull(GitHubIssueDetails.parse(listOf("git","issue","view","id:7","0")))
        assertNull(GitHubIssueDetails.parse(listOf("git","issue","view","a/b","9223372036854775808")))
    }
    @Test fun numericIdRequiresExactMatch() {
        val query=GitHubIssueDetails.parse(listOf("git","issue","view","id:99","7"))!!
        val requests=mutableListOf<String>()
        val reply=GitHubIssueDetails.call(query) { path ->
            requests.add(path)
            if(path=="/repositories/99") wire(JSONObject().put("id",99).put("full_name","a/b")) else wire(row())
        }
        assertEquals(listOf("/repositories/99","/repos/a/b/issues/7"), requests)
        assertEquals("Report",reply.getString("display_title"))
        assertEquals("github_invalid_response", GitHubIssueDetails.call(query) { path ->
            assertEquals("/repositories/99",path); wire(JSONObject().put("id",100).put("full_name","a/b"))
        }.getString("error"))
    }
    @Test fun validatesExactIssueAndResponseRepo() {
        val q=GitHubIssueDetails.Query(7,"a/b")
        for(reply in listOf(row(8),row(7,"other/b"))) {
            assertEquals("github_invalid_response",GitHubIssueDetails.call(q){wire(reply)}.getString("error"))
        }
        assertEquals(404,GitHubIssueDetails.call(q){GitHubCoreReads.Wire(404)}.getInt("http_status"))
    }
    @Test fun authenticatedReadOnlyUsesBoundRepo() {
        val q=GitHubIssueDetails.Query(7,"a/b")
        assertEquals("github_no_matching_current_enrollment",
            GitHubIssueDetails.call(q,"mock","a/c"){error("must not send")}.getString("error"))
        assertEquals("Report",GitHubIssueDetails.call(q,"mock","a/b"){
            assertEquals("/repos/a/b/issues/7",it); wire(row())
        }.getString("title"))
    }
}
