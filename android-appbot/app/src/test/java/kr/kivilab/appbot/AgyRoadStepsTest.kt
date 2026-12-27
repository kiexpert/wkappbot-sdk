package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class AgyRoadStepsTest {
    private val chooser = AgyRoadSteps.Page("accounts.google.com", "/AccountChooser", listOf("a@example.com"))
    private val native = AgyRoadSteps.Page(
        "accounts.google.com", "/signin/oauth/v3/firstparty/nativeapp", listOf("취소", "로그인"))
    private val callback = AgyRoadSteps.Page("antigravity.google", "/oauth-callback", listOf("확인"))

    private fun road(named: String? = null, accounts: List<String> = listOf("a@example.com")) =
        AgyRoadSteps(named, accounts)

    @Test fun chooserWithOneSignedInAccountChoosesIt() {
        assertEquals(AgyRoadSteps.Step.ChooseAccount, road().decide(chooser))
    }

    @Test fun nativePagePressesTheExactLogInLabel() {
        assertEquals(AgyRoadSteps.Step.Press("로그인"), road().decide(native))
    }

    @Test fun callbackPageTakesTheCode() {
        assertEquals(AgyRoadSteps.Step.TakeCode, road().decide(callback))
    }

    @Test fun noPageIsWait() {
        assertEquals(AgyRoadSteps.Step.Wait, road().decide(null))
    }

    @Test fun lookalikeHostsAreOwnerNeeded() {
        listOf("accounts.google.com.evil.example", "evilaccounts.google.com", "google.com", "antigravity.google.evil.example")
            .forEach { h ->
                assertTrue(h, road().decide(native.copy(host = h)) is AgyRoadSteps.Step.OwnerNeeded)
            }
        assertTrue(road().decide(callback.copy(host = "antigravity.google.evil.example")) is AgyRoadSteps.Step.OwnerNeeded)
    }

    @Test fun passwordPageIsOwnerNeeded() {
        val pwd = AgyRoadSteps.Page("accounts.google.com", "/signin/v2/challenge/pwd", listOf("다음"))
        assertTrue(road().decide(pwd) is AgyRoadSteps.Step.OwnerNeeded)
    }

    @Test fun unknownLabelOnNativePageIsOwnerNeeded() {
        assertTrue(road().decide(native.copy(labels = listOf("취소", "로그인", "허용"))) is AgyRoadSteps.Step.OwnerNeeded)
    }

    @Test fun nativePageWithoutSignInButtonIsOwnerNeeded() {
        assertTrue(road().decide(native.copy(labels = listOf("취소"))) is AgyRoadSteps.Step.OwnerNeeded)
    }

    @Test fun nativePageWithEnglishContinuePressesContinue() {
        assertEquals(AgyRoadSteps.Step.Press("Continue"),
            road().decide(native.copy(labels = listOf("Continue", "취소"))))
    }

    @Test fun twoSignedInAccountsWithoutANameAreOwnerNeeded() {
        assertTrue(road(accounts = listOf("a@example.com", "b@example.com")).decide(chooser) is AgyRoadSteps.Step.OwnerNeeded)
    }

    @Test fun namedAccountIsChosenAndAnUnsignedNameIsRefused() {
        val two = listOf("a@example.com", "b@example.com")
        assertEquals(AgyRoadSteps.Step.ChooseAccount, road("b@example.com", two).decide(chooser))
        assertTrue(road("c@example.com", two).decide(chooser) is AgyRoadSteps.Step.OwnerNeeded)
    }

    @Test fun outputsNeverCarryTheAccountName() {
        val s = road("secret.person@example.com", listOf("secret.person@example.com")).decide(chooser)
        assertFalse(s.toString().contains("secret"))
        assertFalse(s.toString().contains("@"))
    }

    @Test fun onePlanIsAnsweredByItself() {
        assertEquals(1 to "Pro", AgyRoadSteps.planChoice(listOf("Pro"), 1))
    }

    @Test fun twoPlansPreferTheOneNotNamedStarter() {
        assertEquals(2 to "Pro", AgyRoadSteps.planChoice(listOf("Starter", "Pro"), 2))
    }

    @Test fun twoPlansWithNoSingleNonStarterAreOwnerNeeded() {
        assertNull(AgyRoadSteps.planChoice(listOf("Pro", "Ultra"), 2))
        assertNull(AgyRoadSteps.planChoice(listOf("Starter", "Starter"), 2))
    }

    @Test fun planPromptRangeIsParsed() {
        assertEquals(2, AgyRoadSteps.planMaxFromPrompt("Enter plan number (1-2, or q to cancel):"))
        assertNull(AgyRoadSteps.planMaxFromPrompt("Password:"))
    }
}
