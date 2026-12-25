package com.untis.m3e

import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.expressiveLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Presets are seed colors; the whole scheme is derived from them. SYSTEM = wallpaper colors. */
enum class PalettePreset(val label: String, val seed: Color?) {
    SYSTEM("System color", null),
    PURPLE("Purple", Color(0xFF6750A4)),
    BLUE("Blue", Color(0xFF0061A4)),
    GREEN("Green", Color(0xFF2E6B3E)),
    ORANGE("Orange", Color(0xFFB25400)),
    ROSE("Rose", Color(0xFFB3266E)),
}

data class ThemePrefs(
    val mode: ThemeMode = ThemeMode.SYSTEM,
    val palette: PalettePreset = PalettePreset.SYSTEM,
    val oledBlack: Boolean = false,
)

@Composable
fun UntisTheme(prefs: ThemePrefs, content: @Composable () -> Unit) {
    val dark = when (prefs.mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val context = LocalContext.current
    val seed = prefs.palette.seed
    val scheme = when {
        seed != null -> seededScheme(seed, dark)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> expressiveLightColorScheme()
    }
    val resolved = if (dark && prefs.oledBlack) scheme.oledBlack() else scheme

    // System bar icons follow the chosen theme, not the system one.
    val activity = LocalActivity.current
    LaunchedEffect(dark) {
        val window = activity?.window ?: return@LaunchedEffect
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }

    MaterialExpressiveTheme(
        colorScheme = resolved,
        motionScheme = MotionScheme.expressive(),
        shapes = Shapes(),
        typography = Typography(),
        content = content,
    )
}

private fun Color.rotateHue(degrees: Float): Color {
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(toArgb(), hsv)
    hsv[0] = (hsv[0] + degrees + 360f) % 360f
    return Color(android.graphics.Color.HSVToColor(hsv))
}

/** Black or near-black text on light accents, white on dark ones. */
private fun Color.onColor(): Color = if (luminance() > 0.55f) Color(0xFF1B1B1F) else Color.White

/**
 * Material 3 tonal scheme from one seed: primary is the seed, secondary/tertiary are hue
 * rotations, containers are tonal lerps and the neutrals are lightly tinted with the seed.
 */
private fun seededScheme(seed: Color, dark: Boolean): ColorScheme {
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val secondary = seed.rotateHue(-40f)
    val tertiary = seed.rotateHue(55f)
    fun container(c: Color) = lerp(c, if (dark) Color.Black else Color.White, if (dark) 0.62f else 0.82f)
    fun tint(c: Color) = lerp(c, seed, if (dark) 0.08f else 0.05f)
    val primaryContainer = container(seed)
    val secondaryContainer = container(secondary)
    val tertiaryContainer = container(tertiary)
    return base.copy(
        primary = seed,
        onPrimary = seed.onColor(),
        primaryContainer = primaryContainer,
        onPrimaryContainer = primaryContainer.onColor(),
        inversePrimary = lerp(seed, if (dark) Color.White else Color.Black, 0.55f),
        secondary = secondary,
        onSecondary = secondary.onColor(),
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = secondaryContainer.onColor(),
        tertiary = tertiary,
        onTertiary = tertiary.onColor(),
        tertiaryContainer = tertiaryContainer,
        onTertiaryContainer = tertiaryContainer.onColor(),
        background = tint(base.background),
        surface = tint(base.surface),
        surfaceDim = tint(base.surfaceDim),
        surfaceBright = tint(base.surfaceBright),
        surfaceVariant = tint(base.surfaceVariant),
        surfaceContainerLowest = tint(base.surfaceContainerLowest),
        surfaceContainerLow = tint(base.surfaceContainerLow),
        surfaceContainer = tint(base.surfaceContainer),
        surfaceContainerHigh = tint(base.surfaceContainerHigh),
        surfaceContainerHighest = tint(base.surfaceContainerHighest),
    )
}

private fun ColorScheme.oledBlack(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF0A0A0A),
    surfaceContainer = Color(0xFF111111),
    surfaceContainerHigh = Color(0xFF181818),
    surfaceContainerHighest = Color(0xFF202020),
)
