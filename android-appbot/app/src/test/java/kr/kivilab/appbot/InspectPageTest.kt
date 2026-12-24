package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** A screen shaped like a real one: deep chains of nameless panes around rows of clickable entries with two labels each. */
class InspectPageTest {
    private fun node(ref: String, css: String, name: String = "", interactive: Boolean = false) = InspectPage.Node(ref, css, "div",
        if (css == "pane") "Pane" else css, "View", name, "a11y", "", "", listOf("enabled"), intArrayOf(0, 0, 100, 40), interactive)
        .also { it.base = if (interactive) 0 else if (name.isEmpty()) -10 else -5 }

    private fun add(parent: InspectPage.Node, child: InspectPage.Node) = child.also { it.parent = parent; it.index = parent.children.size; parent.children.add(it) }

    private fun screen(): InspectPage.Node {
        val root = node("0", "win")
        var holder = root
        repeat(12) { holder = add(holder, node("0.$it", "pane")) }
        for (i in 1..30) {
            val row = add(add(holder, node("r$i", "pane")), node("c$i", "pane", interactive = true))
            add(row, node("t$i", "text", "Entry number $i"))
            add(row, node("s$i", "text", "Summary of entry $i"))
        }
        return root
    }

    private fun fit(budget: Int, keep: List<String> = emptyList(), json: Boolean = false): InspectPage.Out {
        val root = screen()
        InspectPage.score(root, keep)
        return InspectPage.fit(root, InspectPage.Ctx("pkg", 1, 0, keep.isNotEmpty()), json, budget)
    }

    private fun names(html: String) = Regex("data-name=\"([^\"]+)\"").findAll(html).map { it.groupValues[1] }.toList()

    @Test fun aSmallBudgetKeepsNamedContentNotBareWrappers() {
        for (budget in listOf(1500, 2000, 3000)) {
            val out = fit(budget)
            assertTrue("$budget: ${out.bytes}", out.bytes <= budget && !out.truncated)
            val named = names(out.text)
            assertTrue("$budget: only ${named.size} names", named.size >= 3)
            assertEquals("$budget: the screen reads from the top", "Entry number 1", named.first { it.startsWith("Entry") })
            assertTrue(out.text.contains("elements (lowest score)"))
        }
    }

    @Test fun keepNeverExceedsTheBudgetEvenWhenManyNodesMatch() {
        for (budget in listOf(400, 800, 2000, 3000, 6000)) for (json in listOf(false, true)) {
            val out = fit(budget, listOf("entry"), json)
            assertTrue("$budget json=$json: ${out.bytes}", out.bytes <= budget && !out.truncated)
            assertEquals(out.bytes, out.text.toByteArray().size)
            if (json) JSONObject(out.text)
        }
    }

    @Test fun theKeptTargetIsTheOneThatSurvivesASmallBudget() {
        val kept = names(fit(1500, listOf("number 30")).text)
        assertTrue(kept.toString(), "Entry number 30" in kept)
        assertFalse("Entry number 30" in names(fit(1500).text))
    }

    @Test fun aPageThatFitsIsUntouched() {
        val out = fit(60000)
        assertEquals(out.fullBytes, out.bytes)
        assertEquals(0, out.droppedNodes); assertEquals(0, out.level)
        assertEquals(60, names(out.text).size)
    }
}
