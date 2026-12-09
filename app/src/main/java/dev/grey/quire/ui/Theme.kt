package dev.grey.quire.ui

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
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
import androidx.compose.ui.text.font.AndroidFont
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontLoadingStrategy
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.core.view.WindowCompat
import dev.grey.quire.R
import dev.grey.quire.data.FONT_LIBRON
import dev.grey.quire.data.FONT_LITERATA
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
    // Toolbars and sheets sit just above the page, like #171717 over black.
    val raised = lerp(bg, fg, 0.09f)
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
            onSurfaceVariant = lerp(bg, fg, 0.88f),
            surfaceContainerLowest = bg,
            surfaceContainerLow = raised,
            surfaceContainer = raised,
            surfaceContainerHigh = lerp(bg, fg, 0.12f),
            surfaceContainerHighest = lerp(bg, fg, 0.15f),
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
            FONT_LIBRON -> Libron
            FONT_LITERATA -> Literata
            FONT_SERIF -> FontFamily.Serif
            FONT_SANS -> FontFamily.SansSerif
            FONT_MONO -> FontFamily.Monospace
            else -> store.typeface(font)?.let(::stylesOf) ?: FontFamily.Serif
        }
    }
}

/**
 * Registers italic, bold and bold italic for an imported font so Android fakes the styles a single-style file lacks.
 * Compose synthesis slanted such files but left bold text regular on device.
 */
private fun stylesOf(typeface: Typeface) = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Bold).flatMap { weight ->
        listOf(FontStyle.Normal, FontStyle.Italic).map { style -> StyledFont(typeface, weight, style) }
    },
)

private class StyledFont(val base: Typeface, override val weight: FontWeight, override val style: FontStyle) :
    AndroidFont(FontLoadingStrategy.Blocking, Loader, FontVariation.Settings()) {
    private object Loader : TypefaceLoader {
        override fun loadBlocking(context: Context, font: AndroidFont): Typeface {
            val styled = font as StyledFont
            return Typeface.create(styled.base, styled.weight.weight, styled.style == FontStyle.Italic)
        }

        override suspend fun awaitLoad(context: Context, font: AndroidFont) = loadBlocking(context, font)
    }
}

private val Libron = FontFamily(
    Font(R.font.libron_regular),
    Font(R.font.libron_italic, style = FontStyle.Italic),
    Font(R.font.libron_bold, FontWeight.Bold),
    Font(R.font.libron_bold_italic, FontWeight.Bold, FontStyle.Italic),
)

private val Literata = FontFamily(
    Font(R.font.literata_regular),
    Font(R.font.literata_italic, style = FontStyle.Italic),
    Font(R.font.literata_bold, FontWeight.Bold),
    Font(R.font.literata_bold_italic, FontWeight.Bold, FontStyle.Italic),
)

val Color.faded get() = copy(alpha = alpha * 0.6f)
