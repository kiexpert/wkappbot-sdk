package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class CdpAdapterTest {
    private fun p(vararg a: String) = CdpAdapter.parse(listOf("cdp") + a)

    @Test fun verbsDefaultToTheSdkSlot() {
        assertEquals(CdpAdapter.Parsed.Eval("document.title", 1), p("eval", "document.title"))
        assertEquals(CdpAdapter.Parsed.Click("#go", 1), p("click", "#go"))
        assertEquals(CdpAdapter.Parsed.Type("#in", "hello world", 1), p("type", "#in", "hello", "world"))
        assertEquals(CdpAdapter.Parsed.Shot(1), p("screenshot"))
        assertEquals(CdpAdapter.Parsed.Ports, p("ports"))
    }

    @Test fun slotComesFromTabOrVirtualPort() {
        assertEquals(CdpAdapter.Parsed.Eval("1+1", 3), p("eval", "1+1", "--tab", "3"))
        assertEquals(CdpAdapter.Parsed.Eval("1+1", 3), p("eval", "1+1", "--port", "9223"))
        assertEquals(CdpAdapter.Parsed.Shot(9), p("screenshot", "--port", "9229"))
    }

    @Test fun closeNamesItsTab() {
        assertEquals(CdpAdapter.Parsed.Close(4), p("close", "--tab", "4"))
        assertEquals(CdpAdapter.Parsed.Close(1), p("close")) // the run refuses the SDK tab by name
        assertNull(p("close", "all"))
    }

    @Test fun aRefusedTabNamesWhoHoldsIt() {
        assertTrue("3번 탭" in BrowserTabSlots.refusal(3))
        assertTrue("모두" in BrowserTabSlots.refusal(0))
    }

    @Test fun rejectsMalformedAndOutOfRange() {
        assertNull(p("eval"))
        assertNull(p("eval", "1", "--tab", "0"))
        assertNull(p("eval", "1", "--tab", "10"))
        assertNull(p("eval", "1", "--port", "9230"))
        assertNull(p("eval", "1", "--port", "9220"))
        assertNull(p("eval", "1", "--port", "x"))
        assertNull(p("click"))
        assertNull(p("click", "a", "b"))
        assertNull(p("type", "#in"))
        assertNull(p("screenshot", "extra"))
        assertNull(p("ports", "--tab", "2"))
        assertNull(p("open", "https://a.test"))
        assertNull(CdpAdapter.parse(listOf("browser", "eval", "1")))
    }

    @Test fun onlyDataPagesAreReachable() {
        assertTrue(CdpAdapter.isDataPage("data:text/html,%3Ch1%3Ehi%3C/h1%3E"))
        assertFalse(CdpAdapter.isDataPage("https://example.com"))
        assertFalse(CdpAdapter.isDataPage(null))
        assertEquals(1, CdpAdapter.slotOfPort(9221))
        assertNull(CdpAdapter.slotOfPort(9220))
    }

    @Test fun openRouteTakesPercentEncodedDataPageButNotAnythingElse() {
        val u = "data:text/html,%3Ch1%20id=t%3Ehi%3C/h1%3E"
        assertEquals(2, BrowserOpenRoute.parse(listOf("cdp", "open", u, "--tab", "2"))!!.slot)
        assertNull(BrowserOpenRoute.parse(listOf("cdp", "open", "data:text/html,<h1> x</h1>")))
        assertNull(BrowserOpenRoute.parse(listOf("cdp", "open", "data:application/json,{}")))
    }
}
