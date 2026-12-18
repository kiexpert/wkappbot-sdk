package kr.kivilab.appbot.ui

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Owner 2026-12-18: one screen only. The update card sits on Home; the Settings screen and its entry are gone; a "고급 설정" row on Home expands every
 * control the old Settings screen held, inline, collapsed by default. This is a source-level inventory (no Compose runtime on the JVM); the emulator
 * screenshot job (android-appbot-screenshot-check.sh) proves the same inventory on a real screen, collapsed and expanded, light and dark at 360dp.
 */
class HomeAdvancedSettingsTest {
    private val main = "src/main/java/kr/kivilab/appbot"
    private fun src(rel: String) = File("$main/$rel").readText()

    /** Every testTag the old SettingsScreen held (captured from main before the change), minus the Back button that no longer has a screen to leave. */
    private val oldSettingsTags = listOf(
        "chatgpt_generate_code", "chatgpt_oauth_card", "chatgpt_pairing_code", "chatgpt_revoke_oauth",
        "core_check_button", "core_versions_text",
        "device_bridge_card", "device_bridge_copy_key", "device_bridge_id", "device_bridge_state", "device_bridge_toggle",
        "settings_add_token_button", "settings_add_token_field", "settings_ai_notifications_button",
        "settings_mcp_update_switch", "settings_skip_ad_switch", "settings_video_ad_card",
        "settings_update_install_button", "settings_update_phase_text", "settings_update_progress", "settings_update_recheck_link",
        "token_copy_", "token_revoke_", "token_rotate_", "token_rotate_confirm_",
    )

    @Test fun thereIsNoSettingsScreenAnyMore() {
        val all = File(main).walkTopDown().filter { it.extension == "kt" }.joinToString("\n") { it.readText() }
        assertFalse("fun SettingsScreen still exists", all.contains("fun SettingsScreen("))
        assertFalse("Screen.SETTINGS still exists", all.contains("Screen.SETTINGS") || Regex("enum class Screen \\{[^}]*SETTINGS").containsMatchIn(all))
        assertFalse("the Home Settings button is still wired", all.contains("home_settings_button") || all.contains("onOpenSettings"))
    }

    @Test fun everyControlTheOldSettingsScreenHeldIsStillInTheHomeSources() {
        val ui = File("$main/ui").listFiles { f -> f.extension == "kt" }!!.joinToString("\n") { it.readText() }
        val missing = oldSettingsTags.filter { !ui.contains("\"$it") }
        assertTrue("controls lost from the UI sources: $missing", missing.isEmpty())
    }

    @Test fun theSettingsCardsAreComposedInsideTheAdvancedSectionOnHome() {
        val home = src("ui/HomeScreen.kt")
        val advanced = home.substring(home.indexOf("if (advancedOpen) {"))
        assertTrue("settingsContent() is not inside the expanded section", advanced.contains("settingsContent()"))
        val items = src("ui/SettingsScreen.kt")
        val body = items.substring(items.indexOf("fun androidx.compose.foundation.lazy.LazyListScope.settingsItems("), items.indexOf("private fun DeviceBridgeCard"))
        for (card in listOf("ConnectionInfoCard", "CoreCard", "ChatGptPairingCard", "DeviceBridgeCard", "TokenCard", "AddTokenCard", "SessionCard", "VideoAdCard"))
            assertTrue("$card is not composed by settingsItems", body.contains("$card("))
    }

    @Test fun theUpdateCardSitsOnHomeOutsideTheCollapsedSectionAndTheRowStaysOnTheFirstScreen() {
        val home = src("ui/HomeScreen.kt")
        val card = home.indexOf("item { updateCard() }")
        val toggle = home.indexOf("home_advanced_toggle")
        val section = home.indexOf("if (advancedOpen) {")
        assertTrue("the row comes first so it stays on the first screenful; updateCard() follows it and stays outside the expandable section", toggle in 0 until card && card < section)
        assertTrue(src("MainActivity.kt").contains("UpdateCard("))
    }

    @Test fun theSectionIsCollapsedByDefaultAndTheRowIsLabelledAdvancedSettings() {
        val home = src("ui/HomeScreen.kt")
        assertTrue(src("MainActivity.kt").contains("private var homeAdvancedOpen by mutableStateOf(false)"))
        assertTrue(home.contains("onAdvancedOpenChange(!advancedOpen)"))
        val strings = File("src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("<string name=\"home_advanced_open\">고급 설정</string>"))
    }
}
