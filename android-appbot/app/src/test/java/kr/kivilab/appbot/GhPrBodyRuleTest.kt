package kr.kivilab.appbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** A pull request body holds the Spec, app name and Ref lines, or the gate sends nothing. */
class GhPrBodyRuleTest {
    private fun gate() = McpActionGate { 1_800_000_000_000L }.also {
        it.markOnloadServed("s1")
        it.check("s1", "wkappbot_cli", cli("skill", "search", "open", "a", "request"))
    }
    private fun cli(vararg a: String) = JSONObject().put("args", JSONArray(a.toList()))
    private fun create(body: String?) = JSONObject().put("repository_full_name", "a/b").put("title", "t")
        .put("head", "x").put("base", "main").apply { if (body != null) put("body", body) }
    private fun update() = JSONObject().put("repository_full_name", "a/b").put("pr_number", 1)
    private val spec = "Spec: docs/x.md"
    private val app = "- Claude Code"
    private val ref = "Ref: wkappbot skill read on-load"
    private val full = "What it does.\n\n$spec\n$app\n$ref\n"

    private fun passes(tool: String, args: JSONObject) =
        assertSame(args.toString(), McpActionGate.Decision.Allow, gate().check("s1", tool, args))

    /** Refused, naming the [missing] lines and no other, with an example. */
    private fun missing(tool: String, args: JSONObject, vararg missing: String) {
        val d = gate().check("s1", tool, args)
        assertTrue("expected refusal of $args, got $d", d is McpActionGate.Decision.Refuse)
        d as McpActionGate.Decision.Refuse
        assertEquals("pr-body", d.lock)
        val named = d.text.substringAfter("Missing: ").substringBefore(". Add")
        for (line in listOf("Spec", "App Name", "Ref")) assertEquals("$line in: $named", line in missing, "$line line" in named)
        assertTrue(d.text, "NOT sent" in d.text && "for example" in d.text)
    }

    @Test fun aCompleteBodyPasses() {
        passes("github_create_pull_request", create(full))
        passes("github_create_pull_request", create("Spec: skill on-load\n- WKAppBot\n$ref"))
        passes("github_update_pull_request", update().put("body", full))
    }

    @Test fun crlfAndTrailingBlanksPass() {
        passes("github_create_pull_request", create("x\r\n$spec \r\n$app\r\n$ref\r\n"))
    }

    @Test fun aRefLineMayCarryTheKeepOption() {
        passes("github_create_pull_request", create("$spec\n$app\n$ref --keep 'one quoted sentence, with a comma'"))
        passes("github_create_pull_request", create("$spec\n$app\n$ref --keep \"it's kept\""))
    }

    // The same bodies that `judge` in .github/scripts/pr-duties.js accepts.
    @Test fun lettersDashesSkillReadAndBackticksReadAsInTheGitHubCheck() {
        for (body in listOf(
            "spec: docs/x.md\n- claude code\nref: wkappbot skill read on-load",
            "$spec\n\u2014 Claude Code\n$ref",
            "$spec\n\u2013Codex\n$ref",
            "Spec: skill read on-load\n$app\n$ref",
            "Spec: wkappbot skill read on-load\n$app\n$ref",
            "Spec: `docs/x.md`\n$app\nRef: `wkappbot skill read on-load`",
            "Spec: `skill on-load`\n$app\n$ref",
            "Spec: docs/x.md#part\n$app\n$ref",
        )) passes("github_create_pull_request", create(body))
    }

    @Test fun aSpecThatIsNoPathOrSkillAndAHiddenLineCountAsMissing() {
        for (bad in listOf("Spec: the design", "Spec: /abs/x.md", "Spec: https://a.b/x.md", "Spec: skill read ID", "Spec: `PATH`"))
            missing("github_create_pull_request", create("$bad\n$app\n$ref"), "Spec")
        missing("github_create_pull_request", create("<!--\n$spec\n$app\n$ref\n-->"), "Spec", "App Name", "Ref")
    }

    @Test fun eachMissingLineIsNamed() {
        missing("github_create_pull_request", create("$app\n$ref"), "Spec")
        missing("github_create_pull_request", create("$spec\n$ref"), "App Name")
        missing("github_create_pull_request", create("$spec\n$app"), "Ref")
        missing("github_create_pull_request", create(null), "Spec", "App Name", "Ref")
        missing("github_update_pull_request", update().put("body", ""), "Spec", "App Name", "Ref")
    }

    @Test fun aLineMustStandAloneAndNameAListedApp() {
        missing("github_create_pull_request", create("See $spec\n$app\n$ref"), "Spec")
        missing("github_create_pull_request", create("$spec\n- Some Bot\n$ref"), "App Name")
        missing("github_create_pull_request", create("$spec\n$app\n$ref and more"), "Ref")
    }

    @Test fun anUntouchedPlaceholderCountsAsMissing() {
        missing("github_create_pull_request", create("Spec: PATH\n- Your app name\nRef: wkappbot skill read ID"), "Spec", "App Name", "Ref")
        missing("github_create_pull_request", create("Spec: skill ID\n$app\n$ref"), "Spec")
    }

    @Test fun anUpdateWithoutABodyIsNotJudged() {
        passes("github_update_pull_request", update().put("title", "new"))
        passes("wkappbot_cli", cli("git", "github", "pr-update", "a/b", """{"pr_number":1,"state":"closed"}"""))
    }

    @Test fun theCommandFormsAreJudgedToo() {
        missing("wkappbot_cli", cli("git", "github", "pr-create", "a/b", """{"title":"t","head":"x","base":"main"}"""), "Spec", "App Name", "Ref")
        missing("wkappbot_cli", cli("gh", "api", "-X", "PATCH", "repos/a/b/pulls/1", "-f", "body=hello"), "Spec", "App Name", "Ref")
        passes("wkappbot_cli", cli("git", "github", "pr-create", "a/b", JSONObject().put("title", "t").put("head", "x").put("base", "main").put("body", full).toString()))
    }
}
