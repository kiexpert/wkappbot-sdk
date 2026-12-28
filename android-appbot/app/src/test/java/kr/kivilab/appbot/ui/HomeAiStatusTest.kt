package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeAiStatusTest {
    @Test fun disabledServicesNeverClaimAnAiIsConnectedEvenWithAStaleName() {
        assertEquals(HomeAiStatus.NeedsSetup, homeAiStatus(false, emptyList()))
        assertEquals(HomeAiStatus.NeedsSetup, homeAiStatus(false, listOf("Claude")))
    }

    @Test fun readyServicesWithoutARealNameStillWaitForAnAi() {
        assertEquals(HomeAiStatus.WaitingForAi, homeAiStatus(true, emptyList()))
        assertEquals(HomeAiStatus.WaitingForAi, homeAiStatus(true, listOf("", " ")))
    }

    @Test fun readyServicesWithAnAiNameDisplayTheConnectedState() {
        assertEquals(HomeAiStatus.Connected, homeAiStatus(true, listOf("Claude")))
    }
}
