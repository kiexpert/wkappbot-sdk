package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

/**
 * The shared a11y tree walk: no fixed depth cap (Compose / WebView screens nest a labelled control 36-60+
 * wrapper panes deep), bounded only by the node budget.
 */
class A11yTreeWalkTest {
    private class Node(val name: String, val kids: List<Node?> = emptyList())

    private fun walk(root: Node, budget: Int = 2000, visit: (String, Node) -> Boolean = { _, _ -> true }): Boolean =
        a11yTreeWalk(root, budget, { it.kids.size }, { n, i -> n.kids[i] }, visit)

    /** One labelled control under [panes] nameless wrapper panes, like a Compose / WebView screen. */
    private fun deep(panes: Int, label: String = "Dot"): Node {
        var node = Node(label)
        repeat(panes) { i -> node = Node("pane$i", listOf(node)) }
        return node
    }

    private fun depthOf(root: Node, target: Node): String? {
        var found: String? = null
        walk(root) { ref, n -> if (n === target) found = ref; found == null }
        return found
    }

    @Test fun aControlUnder36To60PlusPanesIsVisitedAtItsFullRef() {
        for (panes in listOf(36, 40, 60, 99, 100, 150)) {
            val dot = Node("Dot")
            var root = dot
            repeat(panes) { i -> root = Node("pane$i", listOf(root)) }
            assertEquals("0" + ".0".repeat(panes), depthOf(root, dot))
        }
    }

    @Test fun theWholeDeepTreeIsVisitedNotCutAtAnyFixedDepth() {
        val visited = ArrayList<String>()
        val truncated = walk(deep(60)) { ref, n -> visited.add("$ref=${n.name}"); true }
        assertFalse(truncated)
        assertEquals(61, visited.size)
        assertEquals("0", visited.first().substringBefore('='))
        assertEquals("0" + ".0".repeat(60) + "=Dot", visited.last())
    }

    @Test fun theNodeBudgetStillEndsAChainDeeperThanIt() {
        val dots = ArrayList<String>()
        val truncated = walk(deep(300), budget = 100) { _, n -> if (n.name == "Dot") dots.add(n.name); true }
        assertTrue(truncated)
        assertTrue(dots.isEmpty())
    }

    @Test fun budgetCountsEveryVisitedNodeAndEndsExactly() {
        val visited = ArrayList<String>()
        assertFalse(walk(Node("root", listOf(Node("a"), Node("b"))), budget = 3) { ref, _ -> visited.add(ref); true })
        assertEquals(listOf("0", "0.0", "0.1"), visited)
        visited.clear()
        assertTrue(walk(Node("root", listOf(Node("a"), Node("b"))), budget = 2) { ref, _ -> visited.add(ref); true })
        assertEquals(listOf("0", "0.0"), visited)
    }

    @Test fun visitReturningFalseStopsWithoutReportingTruncation() {
        val visited = ArrayList<String>()
        val root = Node("root", listOf(Node("a"), Node("b"), Node("c")))
        val truncated = walk(root) { ref, _ -> visited.add(ref); visited.size < 2 }
        assertFalse(truncated)
        assertEquals(listOf("0", "0.0"), visited)
    }

    @Test fun aNullChildSlotKeepsItsIndexInTheRef() {
        val dot = Node("Dot")
        val root = Node("root", listOf(null, Node("pane", listOf(dot))))
        assertEquals("0.1.0", depthOf(root, dot))
    }

    @Test fun aCyclicChildIsVisitedOnceAndTheWalkEndsWithoutTruncation() {
        class Cycle { var kid: Cycle? = null }
        val c = Cycle(); c.kid = c
        var seen = 0
        val truncated = a11yTreeWalk(c, 50, { 1 }, { n, _ -> n.kid }, { _, _ -> seen++; true })
        assertFalse(truncated)
        assertEquals(1, seen)
    }

    @Test fun aSharedChildIsVisitedOnlyOnce() {
        val shared = Node("shared")
        val root = Node("root", listOf(Node("a", listOf(shared)), Node("b", listOf(shared))))
        val visited = ArrayList<String>()
        val truncated = walk(root) { ref, n -> visited.add("$ref=${n.name}"); true }
        assertFalse(truncated)
        assertEquals(listOf("0=root", "0.0=a", "0.0.0=shared", "0.1=b"), visited)
    }
}
