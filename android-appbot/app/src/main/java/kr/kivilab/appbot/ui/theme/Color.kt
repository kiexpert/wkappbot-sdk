package kr.kivilab.appbot.ui.theme

import androidx.compose.ui.graphics.Color

// Static fallback palette, used only on API < 31 (no Android dynamic color) or when the device's
// wallpaper-derived dynamic scheme is unavailable. On API 31+, AppBotTheme prefers the system's
// dynamicLightColorScheme/dynamicDarkColorScheme over all of this.
val SeedBlue80 = Color(0xFFAAC7FF)
val SeedBlue40 = Color(0xFF2E5EA8)
val SeedGreen80 = Color(0xFFB7CCA6)
val SeedGreen40 = Color(0xFF47633A)
val SeedAmber80 = Color(0xFFEFBD95)
val SeedAmber40 = Color(0xFF8A4F1E)
