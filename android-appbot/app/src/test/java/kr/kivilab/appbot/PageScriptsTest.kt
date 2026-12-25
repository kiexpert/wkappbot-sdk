package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class PageScriptsTest {
    @Test fun anExpressionIsACandidateWithoutItsSemicolons() {
        assertEquals("fetch('/x').then(f)", PageScripts.candidate("  fetch('/x').then(f);\n"))
        assertEquals("(async function(){return 1})()", PageScripts.candidate("(async function(){return 1})()"))
        assertEquals("functionName()", PageScripts.candidate("functionName()"))
    }

    @Test fun whatWouldChangeItsMeaningAsAnExpressionIsNot() {
        for (js in listOf("{a:1}", "function f(){}", "async function f(){}", "class A{}", " ; "))
            assertNull(js, PageScripts.candidate(js))
    }

    @Test fun aTrailingCommentCannotSwallowTheWrapping() {
        assertTrue("x // note\n)" in PageScripts.probe("x // note", 1))
        assertTrue("x // note\n)" in PageScripts.watched("x // note", 1))
    }
}
