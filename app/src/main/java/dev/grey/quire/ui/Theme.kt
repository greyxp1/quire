package dev.grey.quire.ui

import android.app.Activity
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.core.view.WindowCompat
import dev.grey.quire.R
import dev.grey.quire.data.ReaderSettings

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

val Libron = FontFamily(
    Font(R.font.libron_regular),
    Font(R.font.libron_italic, style = FontStyle.Italic),
    Font(R.font.libron_bold, FontWeight.Bold),
    Font(R.font.libron_bold_italic, FontWeight.Bold, FontStyle.Italic),
)

/**
 * Opens fully [expanded] so short sheets never clip their content at half height, or else at half height to keep the page
 * in view. It stays below the status bar because otherwise a tall sheet pads its content out from under the bar and the
 * padding shrinks as it is dragged down, so the sheet resizes mid-drag, its anchors move and the drag snaps back and forth.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheet(onDismiss: () -> Unit, expanded: Boolean = true, content: @Composable ColumnScope.() -> Unit) = ModalBottomSheet(
    onDismiss,
    Modifier.statusBarsPadding().displayCutoutPadding(),
    rememberModalBottomSheetState(skipPartiallyExpanded = expanded),
    content = content,
)

val Color.faded get() = copy(alpha = alpha * 0.6f)
