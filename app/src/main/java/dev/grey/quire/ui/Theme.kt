package dev.grey.quire.ui

import android.app.Activity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.core.view.WindowCompat
import dev.grey.quire.data.FONT_MONO
import dev.grey.quire.data.FONT_SANS
import dev.grey.quire.data.FONT_SERIF
import dev.grey.quire.data.ReaderSettings
import dev.grey.quire.data.SettingsStore

/** Derives the whole app palette from the reader colors so library, sheets and pages match. */
@Composable
fun QuireTheme(settings: ReaderSettings, content: @Composable () -> Unit) {
    val bg = settings.background
    val fg = settings.text
    val light = bg.luminance() > 0.5f
    val muted = lerp(bg, fg, 0.12f)
    val scheme = remember(bg, fg) {
        val base = if (light) lightColorScheme() else darkColorScheme()
        base.copy(
            primary = fg,
            onPrimary = bg,
            primaryContainer = muted,
            onPrimaryContainer = fg,
            secondaryContainer = muted,
            onSecondaryContainer = fg,
            background = bg,
            onBackground = fg,
            surface = bg,
            onSurface = fg,
            onSurfaceVariant = fg.copy(alpha = 0.7f),
            surfaceContainerLowest = bg,
            surfaceContainerLow = lerp(bg, fg, 0.04f),
            surfaceContainer = lerp(bg, fg, 0.06f),
            surfaceContainerHigh = lerp(bg, fg, 0.08f),
            surfaceContainerHighest = lerp(bg, fg, 0.1f),
            outline = fg.copy(alpha = 0.4f),
            outlineVariant = fg.copy(alpha = 0.15f),
        )
    }
    val view = LocalView.current
    LaunchedEffect(light) {
        val window = (view.context as? Activity)?.window ?: return@LaunchedEffect
        WindowCompat.getInsetsController(window, view).run {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun rememberFontFamily(store: SettingsStore, font: String): FontFamily {
    return remember(font) {
        when (font) {
            FONT_SERIF -> FontFamily.Serif
            FONT_SANS -> FontFamily.SansSerif
            FONT_MONO -> FontFamily.Monospace
            else -> store.typeface(font)?.let(::FontFamily) ?: FontFamily.Serif
        }
    }
}

val Color.faded get() = copy(alpha = alpha * 0.6f)
