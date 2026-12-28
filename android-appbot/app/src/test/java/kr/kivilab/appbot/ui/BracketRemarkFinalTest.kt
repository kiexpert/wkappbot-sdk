package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test

/** Invented remarks only; no microphone, model or recording. */
class BracketRemarkFinalTest {
    @Test fun aFinalThatIsOnlyBracketedRemarksIsDropped() {
        assertTrue(isBracketRemarkOnly("(끝)"))
        assertTrue(isBracketRemarkOnly("(끄덕끄덕)"))
        assertTrue(isBracketRemarkOnly("[음악]"))
        assertTrue(isBracketRemarkOnly("(웃음) [박수]"))
    }

    @Test fun aFinalThatMixesWordsAndBracketsIsKept() {
        assertFalse(isBracketRemarkOnly("네 (웃음)"))
        assertFalse(isBracketRemarkOnly("[음악] 시작합니다"))
    }

    @Test fun emptyAndBlankFinalsBehaveAsBefore() {
        assertFalse(isBracketRemarkOnly(""))
        assertFalse(isBracketRemarkOnly("   "))
    }

    @Test fun anUnclosedBracketIsWordsNotARemark() {
        assertFalse(isBracketRemarkOnly("(끝"))
    }
}
