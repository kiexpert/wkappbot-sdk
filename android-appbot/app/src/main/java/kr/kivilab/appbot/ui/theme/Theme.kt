package kr.kivilab.appbot.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

private val LightColors = lightColorScheme(
    primary = SeedBlue40,
    secondary = SeedGreen40,
    tertiary = SeedAmber40,
)

private val DarkColors = darkColorScheme(
    primary = SeedBlue80,
    secondary = SeedGreen80,
    tertiary = SeedAmber80,
)

/**
 * App-wide Material 3 theme: dynamic color (wallpaper-derived) on Android 12+ (API 31), a static
 * seed-color scheme below that -- both following light/dark via [isSystemInDarkTheme], which
 * itself follows the system uiMode (so "adb shell cmd uimode night yes/no" switches it with no
 * app-side state needed, same mechanism the ui-screenshots CI job uses).
 */
@Composable
fun AppBotTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> DarkColors
        else -> LightColors
    }
    MaterialTheme(colorScheme = colors, content = content)
}
